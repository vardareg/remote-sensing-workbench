import { indexPixel, type IndexPixel, sample, type Coordinate, type Profile, type Raster } from '../api/results'

// Band math preserves the prepared grid. At floating-point boundaries only
// reuse the exact coordinate: the TIFF pixel scale is authoritative there.
function cell(value: number, start: number, end: number, size: number) {
  const step = (end - start) / size
  const index = (value - start) / step
  const tolerance = 16 * Number.EPSILON * Math.max(1, Math.abs(start), Math.abs(end)) / Math.abs(step)
  if (value !== start && Math.abs(index - Math.round(index)) <= tolerance) return
  return Math.floor(index)
}

type Pending = { controller: AbortController, readers: number, result: Promise<Profile> }

export function inspectionSession() {
  const confirmed = new Map<string, Profile>()
  const pending = new Map<string, Pending>()

  return async (id: string, grid: Raster, point: Coordinate, signal: AbortSignal): Promise<Profile> => {
    signal.throwIfAborted()
    // A geographic point on a projected grid must be located by the server.
    const column = grid.srid === 4326 ? cell(point.longitude, grid.west, grid.east, grid.width) : undefined
    const row = grid.srid === 4326 ? cell(point.latitude, grid.north, grid.south, grid.height) : undefined
    const exact = column === undefined || row === undefined
    const key = exact ? `${id}@${point.longitude},${point.latitude}` : `${id}:${column},${row}`
    const hit = confirmed.get(key)
    if (hit) return { ...hit, coordinate: point }

    let task = pending.get(key)
    if (!task) {
      const controller = new AbortController()
      const result = sample(id, point, controller.signal).then(profile => {
        controller.signal.throwIfAborted()
        if (profile.pixel.column >= grid.width || profile.pixel.row >= grid.height
          || (!exact && (column !== profile.pixel.column || row !== profile.pixel.row))) {
          throw new Error('The selected pixel does not match the prepared grid.')
        }
        confirmed.set(key, profile)
        if (exact) confirmed.set(`${id}:${profile.pixel.column},${profile.pixel.row}`, profile)
        while (confirmed.size > 256) confirmed.delete(confirmed.keys().next().value!)
        return profile
      }).finally(() => {
        if (pending.get(key)?.controller === controller) pending.delete(key)
      })
      task = { controller, readers: 0, result }
      pending.set(key, task)
    }
    const shared = task
    shared.readers++
    function release() {
      shared.readers--
      // A second click in the same cell can immediately replace this reader.
      queueMicrotask(() => {
        if (!shared.readers && pending.get(key) === shared) {
          pending.delete(key)
          shared.controller.abort()
        }
      })
    }
    signal.addEventListener('abort', release, { once: true })
    try {
      const profile = await shared.result
      signal.throwIfAborted()
      return { ...profile, coordinate: point }
    } finally {
      signal.removeEventListener('abort', release)
      if (!signal.aborted) release()
    }
  }
}

export const inspectPixel = inspectionSession()

// Keep the established CSV columns. Date-qualify both profiles so an exported difference
// cannot be mistaken for a measurement of just the earlier product.
export function pairedProfile(pair: { before: string, after: string, start: string, end: string },
  profiles: ReadonlyMap<string, Profile>): Profile | undefined {
  const earlier = profiles.get(pair.before)
  const later = profiles.get(pair.after)
  if (!earlier || !later || earlier.pixel.column !== later.pixel.column || earlier.pixel.row !== later.pixel.row
    || earlier.coordinate.longitude !== later.coordinate.longitude || earlier.coordinate.latitude !== later.coordinate.latitude) return
  return { ...earlier, bands: [earlier, later].flatMap((profile, i) =>
    profile.bands.map(b => ({ ...b, name: (i ? pair.end : pair.start) + ' ' + b.name }))) }
}

export type Reading = { id: string, label: string, cell?: IndexPixel }

export async function readIndices(layers: { id: string, label: string }[], profile: Profile,
  signal: AbortSignal, cache: Map<string,IndexPixel>) {
  const readings: Reading[] = [...new Map(layers.map(l => [l.id, l])).values()].map(l => ({...l}))
  const { row, column } = profile.pixel
  let cursor = 0
  async function worker() {
    while (cursor < readings.length) {
      signal.throwIfAborted()
      const reading = readings[cursor++]
      const key = reading.id + ':' + column + ',' + row
      try {
        const cell = cache.get(key) ?? await indexPixel(reading.id, profile.coordinate, signal)
        signal.throwIfAborted()
        if (cell.column === column && cell.row === row) {
          reading.cell = cell
          cache.set(key,cell)
          if (cache.size > 512) cache.delete(cache.keys().next().value!)
        }
      } catch {
        signal.throwIfAborted()
      }
    }
  }
  await Promise.all(Array.from({length: Math.min(4,readings.length)}, worker))
  return readings
}
