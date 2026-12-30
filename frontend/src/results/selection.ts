import type { Job, Output } from '../api/jobs'
import type { Definition } from '../api/pipelines'
import { sameGrid, type Coordinate, type Metadata, type Raster } from '../api/results'

export { sameGrid }

export function supportsPixelGrid(raster?: Pick<Raster, 'width' | 'height'> | null) {
  return !!raster && raster.width <= 64 && raster.height <= 64
}

export function resultList(job: Job) {
  if (job.state === 'SUCCEEDED') {
    return Object.entries(job.results).map(([name, output]) => ({ name, output }))
  }
  if (job.state !== 'FAILED') return []
  return job.stages.flatMap(stage => Object.entries(stage.outputs).map(([port, output]) => ({
    name: `${stage.stageId}.${port}`, output,
  })))
}

export function resultBundles(results: Job['results']) {
  const bundles = new Map<string, { output: Output, names: string[] }>()
  for (const [name, output] of Object.entries(results)) {
    if (output.type !== 'RESULT_BUNDLE') continue
    const bundle = bundles.get(output.artifactId)
    if (bundle) bundle.names.push(name)
    else bundles.set(output.artifactId, { output, names: [name] })
  }
  return [...bundles.values()]
}

// A historical bundle may have used an index on the wrong input. Cross-check its
// child against the actual published layer before enabling the shortcut.
export function bundleShortcut(port: string, child: Metadata, layers: { item: Metadata }[]) {
  const layer = layers.find(({ item }) => item.artifactId === child.artifactId)?.item
  const names = child.raster?.bandNames
  const band = names?.length === 1 ? names[0] : undefined
  if (!band?.trim() || child.type !== 'DERIVED_RASTER' || layer?.type !== child.type
    || !layer.raster || !child.raster || !sameGrid(child.raster, layer.raster)
    || layer.raster.bandNames?.length !== 1 || layer.raster.bandNames[0] !== band) {
    return { port, label: 'Unavailable', warning: `Cannot verify the layer for input ${port}.` }
  }
  return { port, label: band, id: layer.artifactId,
    warning: band === port.toUpperCase() ? undefined : `Saved input ${port} contains ${band}.` }
}

// A bundle child retains the producing stage's artifact ID. Follow that stage's
// incoming edge, since different branches can use different preparation stages.
export function preparedId(job: Job, output: Output, definition?: Definition) {
  const producers = job.stages.filter(stage => Object.values(stage.outputs).some(item =>
    item.artifactId === output.artifactId && item.type === output.type))
  if (producers.length !== 1) return
  if (output.type === 'PREPARED_RASTER') return output.artifactId
  if (output.type !== 'DERIVED_RASTER' || definition?.id !== job.pipelineId
    || definition.revision !== job.revision) return
  const sources = new Set<string>()
  const pending = [producers[0].stageId]
  const visited = new Set<string>()
  while (pending.length) {
    const id = pending.pop()!
    if (visited.has(id)) continue
    visited.add(id)
    for (const { source, target } of definition.edges) {
      if (target.stageId !== id) continue
      const matches = job.stages.filter(item => item.stageId === source.stageId)
      if (matches.length !== 1) return
      const parent = matches[0].outputs[source.portName]
      if (!parent) return
      if (parent.type === 'PREPARED_RASTER') sources.add(parent.artifactId)
      if (parent.type === 'DERIVED_RASTER') pending.push(source.stageId)
    }
  }
  if (sources.size === 1) return [...sources][0]
}

export function contains(bounds: Raster, { longitude, latitude }: Coordinate) {
  return longitude >= bounds.west && longitude < bounds.east
    && latitude <= bounds.north && latitude > bounds.south
}

export function mapPoint(bounds: Raster, x: number, y: number): Coordinate {
  return {
    longitude: bounds.west + x * (bounds.east - bounds.west),
    latitude: bounds.north - y * (bounds.north - bounds.south),
  }
}

export function originalId(job: Job, prepared: string, definition: Definition) {
  if (job.pipelineId !== definition.id || job.revision !== definition.revision) return
  const owners = job.stages.filter(stage => Object.values(stage.outputs).some(output =>
    output.artifactId === prepared && output.type === 'PREPARED_RASTER'))
  if (owners.length !== 1) return
  const edges = definition.edges.filter(edge => edge.target.stageId === owners[0].stageId)
  if (edges.length !== 1) return
  const { source } = edges[0]
  const inputs = job.stages.filter(stage => stage.stageId === source.stageId)
  if (inputs.length !== 1) return
  const output = inputs[0].outputs[source.portName]
  if (output?.type === 'SOURCE_RASTER') return output.artifactId
}

export type View = { zoom: number, dx: number, dy: number }
export const initialView = { zoom: 1, dx: 0, dy: 0 }

export function imageBox(bounds: Raster) {
  const ratio = (bounds.east - bounds.west) / (bounds.north - bounds.south)
  const w = Math.min(320, 240 * ratio)
  const h = Math.min(240, 320 / ratio)
  return { x: (320 - w) / 2, y: (240 - h) / 2, w, h }
}

// Both client coordinates and the SVG viewport use CSS pixels, including on high-DPI displays.
export function svgPoint(box: Pick<DOMRect, 'left' | 'top' | 'width' | 'height'>, frame: ReturnType<typeof imageBox>, x: number, y: number) {
  const scale = Math.min(box.width / frame.w, box.height / frame.h)
  return { x: 160 + (x - box.left - box.width / 2) / scale, y: 120 + (y - box.top - box.height / 2) / scale }
}

export type MapPick = Coordinate | { column: number, row: number }

// Locate a second native grid in the active map frame, even when centre-based crops differ at the edges.
export function layerBox(grid: Raster, frame: Raster) {
  const box = imageBox(frame)
  const sx = box.w / (frame.east - frame.west)
  const sy = box.h / (frame.north - frame.south)
  return { x: box.x + (grid.west - frame.west) * sx, y: box.y + (frame.north - grid.north) * sy,
    w: (grid.east - grid.west) * sx, h: (grid.north - grid.south) * sy }
}

export function pointAt(grid: Raster, view: View, point: { x: number, y: number }, frame = grid) {
  const box = layerBox(grid, frame)
  const x = ((point.x - 160 - view.dx) / view.zoom + 160 - box.x) / box.w
  const y = ((point.y - 120 - view.dy) / view.zoom + 120 - box.y) / box.h
  if (x >= 0 && x < 1 && y >= 0 && y < 1) {
    return grid.srid === 4326 ? mapPoint(grid, x, y)
      : { column: Math.floor(x * grid.width), row: Math.floor(y * grid.height) }
  }
}

// Round outwards to keep partially visible native cells in the fetched window.
export function visibleWindow(grid: Raster, view: View, frame = grid) {
  const { x, y, w, h } = layerBox(grid, frame)
  const { zoom, dx, dy } = view
  const viewport = imageBox(frame)
  const left = (160 - x + (viewport.x - 160 - dx) / zoom) * grid.width / w
  const top = (120 - y + (viewport.y - 120 - dy) / zoom) * grid.height / h
  const column = Math.max(0, Math.floor(left))
  const row = Math.max(0, Math.floor(top))
  const end = Math.min(grid.width, Math.ceil(left + viewport.w * grid.width / (w * zoom)))
  const bottom = Math.min(grid.height, Math.ceil(top + viewport.h * grid.height / (h * zoom)))
  return { column, row, width: end - column, height: bottom - row }
}

export function moveView(grid: Raster, zoom: number, dx: number, dy: number) {
  const { w, h } = imageBox(grid)
  const clamp = (value: number, max: number) => Math.min(max, Math.max(-max, value))
  return { zoom, dx: clamp(dx, Math.max(0, (w * (zoom - 1)) / 2)),
    dy: clamp(dy, Math.max(0, (h * (zoom - 1)) / 2)) }
}


// Resolve a report through its exact incoming port, never through its band name.
export function summaryOwner(job: Job, graph: Definition, stageId: string, portName: string) {
  if (graph.id !== job.pipelineId || graph.revision !== job.revision) return
  const edges = graph.edges.filter(e => e.target.stageId === stageId && e.target.portName === portName)
  if (edges.length !== 1) return
  const source = edges[0].source
  const parents = job.stages.filter(stage => stage.stageId === source.stageId)
  if (parents.length !== 1) return
  const output = parents[0].outputs[source.portName]
  if (output?.type.endsWith('_RASTER')) return output.artifactId
}
