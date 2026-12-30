import { isUuid } from './jobs'
import { request } from './platform'
import { cellSize, validGrid, type Raster } from './results'
import { envelope, polygonError, vertices } from '../workflow/polygon'
import { bounds, isRegion, type Region } from '../workflow/region'

export type ThresholdReport = {
  schemaVersion: 1
  jobId: string
  sourceArtifactId: string
  comparison: 'GT'
  index: 'NDVI' | 'NDWI' | 'NDMI' | 'NBR' | 'deltaNDVI' | 'deltaNDWI' | 'deltaNDMI' | 'dNBR'
  threshold: number
  grid: Raster
  selection: Region
  cellAreaM2: number
  area: {
    selectedCells: number
    outsideCells: number
    invalidCells: number
    validCells: number
    aboveCells: number
    validHectares: number
    aboveHectares: number
    percentOfValid: number | null
  }
  undefinedReason: 'NO_VALID_CELLS' | null
}

function matchesSelection(grid: Raster, selection: Region) {
  if (!selection || !isRegion(selection) || selection.epsg !== grid.srid || typeof selection.fullScene !== 'boolean'
    || selection.west >= selection.east || selection.south >= selection.north
    || !bounds.every(k => Number.isInteger(selection[k]) && Number.isInteger(grid[k]))) return false
  if (selection.fullScene && selection.polygon !== undefined) return false
  if (selection.fullScene && !grid.dates) return selection.polygon === undefined && bounds.every(k => selection[k] === grid[k])
  if (selection.polygon !== undefined) {
    const ring = vertices(selection.polygon)
    if (polygonError(ring)) return false
    const box = envelope(ring)
    if (!bounds.every(k => box[k] === selection[k])) return false
  }
  // Include the outermost centres, exclude their immediate neighbours. The requested
  // edges may be up to half a cell from the cropped TIFF edges in either direction.
  const half = cellSize(grid) / 2
  return bounds.every(k => {
    const edge = Number(selection[k])
    const inset = k === 'west' || k === 'south' ? edge - grid[k] : grid[k] - edge
    return (!!grid.dates || -half < inset) && inset <= half
  })
}

export function validThresholdReport(data: ThresholdReport) {
  const { grid, area, selection, cellAreaM2 } = data
  if (data.schemaVersion !== 1 || data.comparison !== 'GT' || !Number.isFinite(data.threshold)
    || !isUuid(data.jobId) || !isUuid(data.sourceArtifactId)
    || !(grid?.dates?.role === 'difference' ? ['deltaNDVI', 'deltaNDWI', 'deltaNDMI', 'dNBR'] :
      ['NDVI', 'NDWI', 'NDMI', 'NBR']).includes(data.index)
    || !grid || !validGrid(grid) || grid.srid === 4326 || grid.bandNames?.length !== 1
    || grid.bandNames[0] !== data.index || cellAreaM2 !== cellSize(grid) ** 2 || !area
    || grid.noData !== -1e10 || !matchesSelection(grid, selection)) return false
  if (grid.dates && grid.dates.order !== (['NBR', 'dNBR'].includes(data.index) ? 'before - after' : 'after - before')) return false
  const { selectedCells, outsideCells, invalidCells, validCells, aboveCells, percentOfValid } = area
  return [selectedCells, outsideCells, invalidCells, validCells, aboveCells].every(n => Number.isSafeInteger(n) && n >= 0)
    && selectedCells > 0 && selectedCells + outsideCells === grid.width * grid.height
    && (selection.polygon !== undefined || !!grid.dates || outsideCells === 0)
    && invalidCells + validCells === selectedCells && aboveCells <= validCells
    && area.validHectares === validCells * cellAreaM2 / 10000
    && area.aboveHectares === aboveCells * cellAreaM2 / 10000
    && (validCells === 0 ? percentOfValid === null && data.undefinedReason === 'NO_VALID_CELLS'
      : percentOfValid === 100 * aboveCells / validCells && data.undefinedReason === null)
}

export function getThresholdReport(url: string, signal: AbortSignal) {
  return request<ThresholdReport>(url, { signal }, validThresholdReport)
}
