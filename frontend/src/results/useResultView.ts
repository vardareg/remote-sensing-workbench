import { useEffect, useRef, useState } from 'react'
import { cellLocation, type IndexPixel, type Metadata, type Profile } from '../api/results'
import type { Raster } from '../api/results'
import { ApiError } from '../api/platform'
import { formatCoordInput } from '../format'
import { readIndices, inspectPixel, type Reading } from './inspection'
import { contains, type MapPick } from './selection'

type Target = Reading & { source?: string, grid?: Raster }

export function useResultView(item: Metadata, source?: string, layers?: Target[]) {
  const bounds = item.raster
  const [longitude, setLongitude] = useState('')
  const [latitude, setLatitude] = useState('')
  const [profiles, setProfiles] = useState<Map<string, Profile>>(new Map())
  const profile = source ? profiles.get(source) : undefined
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const current = useRef<AbortController | null>(null)
  const generation = useRef(0)
  useEffect(() => () => {
    generation.current++
    current.current?.abort()
  }, [])
  const [readings, setReadings] = useState<Reading[]>([])
  const cache = useRef(new Map<string,IndexPixel>())
  const pixel = readings.find(r => r.id === item.artifactId)?.cell

  function resetSelection() {
    generation.current++
    current.current?.abort()
    setProfiles(new Map())
    setReadings([])
    setError('')
    setBusy(false)
  }

  async function inspect(pick: MapPick, clicked = source, grid = bounds) {
    resetSelection()
    if (!clicked || !grid) return
    if ('longitude' in pick && grid.srid === 4326 && !contains(grid, pick)) {
      setError('Outside raster. West and north edges are included, east and south excluded.')
      return
    }
    const selection = generation.current
    const controller = new AbortController()
    current.current = controller
    setBusy(true)
    try {
      const point = 'column' in pick
        ? await cellLocation(clicked, pick.column, pick.row, controller.signal) : pick
      if (generation.current !== selection) return
      if ('column' in pick) {
        setLongitude(formatCoordInput(point.longitude, 7))
        setLatitude(formatCoordInput(point.latitude, 7))
      }
      const result = await inspectPixel(clicked, grid, point, controller.signal)
      if (generation.current !== selection) return
      if ('column' in pick && (pick.column !== result.pixel.column || pick.row !== result.pixel.row)) {
        throw new Error('The selected pixel does not match the prepared grid.')
      }
      const sampled = new Map([[clicked, result]])
      setProfiles(sampled)
      const targets: Target[] = layers ?? (item.type === 'DERIVED_RASTER' ? [{ id: item.artifactId, label: '' }] : [])
      // A single geographic location may have different row and column numbers on each preparation.
      const grids = new Map(targets.map(t => [t.source ?? clicked, t.grid ?? grid]))
      const groups = await Promise.all([...grids].map(async ([id, raster]) => {
        const requested = targets.filter(t => (t.source ?? clicked) === id)
        try {
          const local = id === clicked ? result : await inspectPixel(id, raster, point, controller.signal)
          const values = await readIndices(requested, local, controller.signal, cache.current)
          return { profile: local, values }
        } catch {
          controller.signal.throwIfAborted()
          // Slightly different crop extents can put a border point outside the other grid.
          return { profile: undefined, values: requested as Reading[] }
        }
      }))
      const next = groups.flatMap(group => group.values)
      const complete = new Map(sampled)
      for (const group of groups) if (group.profile) complete.set(group.profile.preparedRasterId, group.profile)
      if (generation.current !== selection) return
      setProfiles(complete)
      setReadings(next)
      if (!layers && next.length && !next[0].cell) setError('Index value unavailable. Prepared bands are shown below.')
    } catch (cause) {
      if (generation.current !== selection) return
      if (cause instanceof ApiError && cause.status === 503) setError('Spectral profiles are temporarily unavailable. Try again later.')
      else if (cause instanceof ApiError && cause.status === 422) setError('Outside the prepared raster. Choose another pixel.')
      else setError(cause instanceof Error ? cause.message : 'Sampling failed.')
    } finally {
      if (generation.current === selection) setBusy(false)
    }
  }

  function select(point: MapPick, clicked?: string, grid?: Raster) {
    if ('longitude' in point) {
      setLongitude(formatCoordInput(point.longitude))
      setLatitude(formatCoordInput(point.latitude))
    }
    void inspect(point, clicked, grid)
  }

  function clear() {
    resetSelection()
    setLongitude('')
    setLatitude('')
  }

  const unavailable = !busy && source && !profile && profiles.size ? 'Point outside this grid or profile unavailable.' : ''
  return { longitude, latitude, profile, profiles, readings: layers ? readings : undefined, pixel, error: error || unavailable, busy, select, clear, inspect, resetSelection, setLongitude, setLatitude }
}
