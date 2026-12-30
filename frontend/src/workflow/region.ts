import type { Product, ProductGrid } from '../api/products'
import { countCentres, envelope, polygonError, vertices } from './polygon'
import { areaKey, type Choice } from './operations'
import type { Value } from '../api/platform'

export const bounds = ['west', 'north', 'east', 'south'] as const
// Incomplete numeric edits must stay editable in Basic and cannot be executed.
export type Region = { epsg: number, fullScene?: boolean, polygon?: string } & Record<typeof bounds[number], number | ''>
export const regionKeys = ['epsg', ...bounds] as const

export function isRegion(values: Record<string, Value>): values is Region {
  return Object.keys(values).length === regionKeys.length + Number('fullScene' in values) + Number('polygon' in values)
    && (!('polygon' in values) || typeof values.polygon === 'string')
    && (!('fullScene' in values) || typeof values.fullScene === 'boolean') && Number.isInteger(values.epsg)
    && bounds.every(key => values[key] === '' || Number.isFinite(values[key]))
}

export function square(grid: ProductGrid, col = grid.width / 2, row = grid.height / 2): Region {
  const size = Math.min(200, grid.width, grid.height)
  const start = (centre: number, cells: number) => Math.min(cells - size, Math.max(0, Math.floor(centre - size / 2)))
  const west = grid.transform[0] + start(col, grid.width) * grid.metres
  const north = grid.transform[3] - start(row, grid.height) * grid.metres
  return { epsg: grid.epsg, west, east: west + size * grid.metres, north, south: north - size * grid.metres }
}

export function fullTile(grid: ProductGrid) {
  const [west, , , north] = grid.transform
  return { epsg: grid.epsg, west, north, south: north - grid.height * grid.metres, east: west + grid.width * grid.metres, fullScene: true } satisfies Region
}

// Four indices on the full reference footprint. Sentinel stores 48 bytes per cell
// on each of two grids, Landsat 86 on one. Each difference adds a Float64 layer.
// The server checks the actual overlap, scratch and reserve before admission.
export function fullSceneGB(product: Pick<Product, 'version' | 'grids'>, paired: boolean) {
  const { width, height } = product.grids[0]
  const landsat = product.version === 2
  const oneDate = landsat ? 86 : 48 + 48 / 4
  const differences = 8 * (landsat ? 4 : 2 + 2 / 4)
  const bytes = width * height * (paired ? 2 * oneDate + differences : oneDate)
  return (bytes / 1e9).toFixed(1)
}

export function shortwave(key: string) {
  return key === 'band-math/NDMI' || key === 'band-math/NBR'
}

export function areaAnalysis(product: Product, op: Choice, gridKey: string, paired: boolean) {
  const metres = product.version === 1 && shortwave(gridKey) ? 20 : product.grids[0].metres
  const label = op.key === areaKey && paired ? 'Threshold on change'
    : op.plugin.id === 'band-math' ? op.operationId : op.label
  return { metres, label }
}

export function selectedGrids(product: Product, keys: string[]) {
  if (product.version !== 1 || !keys.some(shortwave)) return [product.grids[0]]
  return product.grids.filter(g => g.metres === 20 || g.metres === 10 && keys.some(k => k !== areaKey && !shortwave(k)))
}

// The earlier scene supplies the target grid for both dates. For different UTM
// zones the server computes the projected overlap, using the same original area.
export function areaSelection(product: Product, analyses: string[], area: Region, later?: Product | null) {
  const [grid, second] = selectedGrids(product, analyses)
  const check = (g: ProductGrid) => selection(g, area, later?.grids.find(other => other.metres === g.metres))
  const main = check(grid)
  const extra = second && check(second)
  return { grid, second, main, extra, error: main.error ?? extra?.error }
}

export function selection(grid: ProductGrid, area: Region, later?: ProductGrid) {
  const [x, , , y] = grid.transform
  const { west, north, east, south } = area
  if (west === '' || east === '' || north === '' || south === '' || !bounds.every(key => Number.isInteger(area[key]))) {
    return { error: 'Enter all four edges in whole metres.' }
  }
  const polygon = area.polygon === undefined ? undefined : vertices(area.polygon)
  const step = grid.metres
  if (polygon) {
    if (area.fullScene) return { error: 'Choose a polygon or Full scene.' }
    const error = polygonError(polygon)
    if (error) return { error }
    const box = envelope(polygon)
    if (bounds.some(key => box[key] !== area[key])) return { error: 'The edges must match the polygon bounds.' }
  }
  if (!isRegion(area) || grid.epsg !== area.epsg) {
    return { error: `This area uses EPSG:${area.epsg}. Choose an area on the ${step} m grid in EPSG:${grid.epsg}.` }
  }
  const tile = fullTile(grid)
  if (east <= x || west >= Number(tile.east) || north <= Number(tile.south) || south >= y) {
    return { error: 'The selection does not intersect this tile.' }
  }
  if (west >= east || south >= north || west < x || east > Number(tile.east) || north > y || south < Number(tile.south)) {
    return { error: polygon ? 'Keep every vertex inside the tile.' : 'Choose a rectangle inside this tile. Click the preview to reset the area.' }
  }
  const column = Math.ceil((west - x - step/2) / step) || 0
  const row = Math.ceil((y - north - step/2) / step) || 0
  const width = Math.floor((east - x - step/2) / step) + 1 - column
  const height = Math.floor((y - south - step/2) / step) + 1 - row
  const cells = polygon ? countCentres(grid, polygon, row, height) : width * height
  let error
  if (!cells) error = 'Include at least one ' + step + ' m cell centre.'
  else if (area.fullScene) {
    if (bounds.some(key => tile[key] !== area[key])) error = 'Full scene requires the exact tile bounds.'
  } else if (cells === grid.width * grid.height) error = 'Choose Full scene to process the entire tile.'
  if (!error && later?.epsg === grid.epsg) {
    const [left, , , top] = later.transform
    const right = left + later.metres * later.width
    const bottom = top - later.metres * later.height
    const first = Math.max(column, Math.ceil((left - x - step / 2) / step))
    const last = Math.min(column + width, Math.floor((right - x - step / 2) / step) + 1)
    const start = Math.max(row, Math.ceil((y - top - step / 2) / step))
    const end = Math.min(row + height, Math.floor((y - bottom - step / 2) / step) + 1)
    if (first >= last || start >= end || polygon && (first !== column || last !== column + width ||
      start !== row || end !== row + height) && !countCentres(grid, polygon, start, end - start, first, last)) {
      error = `Include at least one ${step} m cell centre covered by both dates.`
    }
  }
  return { column, row, width, height, cells, error }
}
