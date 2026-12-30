import { isUuid, type Output } from './jobs'
import { validQuality, type QualitySummary } from './quality'
import { request } from './platform'

export type Coordinate = { longitude: number, latitude: number }
export type AcquisitionPair = {
  before: string, after: string, beforeProduct: string, afterProduct: string,
  role: 'before' | 'after' | 'difference', order: 'before - after' | 'after - before'
}
export type Raster = {
  dates?: AcquisitionPair
  noData?: number | null
  bandNames?: string[]
  srid: number
  width: number
  height: number
  west: number
  east: number
  north: number
  south: number
}
export type Metadata = Output & {
  sizeBytes?: number
  numericGeoTiff?: boolean
  jointValid?: number
  quality?: Record<string, QualitySummary>
  raster: Raster | null
  previewUrl: string | null
  profileUrl: string | null
  bundleUrl: string | null
  thresholdReportUrl?: string
}
export type Profile = {
  preparedRasterId: string
  coordinate: Coordinate
  pixel: { column: number, row: number }
  bands: { name: string, value: number | null }[]
}
type Bundle = { ndvi: Metadata, ndwi: Metadata, profile: Metadata }

const path = (id: string) => `/api/artifacts/${id}`

export const cellSize = (grid: Raster) => (grid.east - grid.west) / grid.width

export function sameGrid(a: Raster, b: Raster) {
  return a.srid === b.srid && a.width === b.width && a.height === b.height &&
    a.north === b.north && a.west === b.west && a.south === b.south && a.east === b.east
}

export function validGrid(r: Raster) {
  const dates = r.dates
  if (dates && (!['before', 'after', 'difference'].includes(dates.role) || !dates.beforeProduct || !dates.afterProduct
    || !Number.isFinite(Date.parse(dates.before)) || !(Date.parse(dates.before) < Date.parse(dates.after))
    || !['before - after', 'after - before'].includes(dates.order))) return false
  if (!Number.isInteger(r.width) || r.width <= 0 || !Number.isInteger(r.height) || r.height <= 0
    || ![r.west, r.east, r.north, r.south].every(Number.isFinite)) return false
  if (r.srid === 4326) return -180 <= r.west && r.west < r.east && r.east <= 180
    && -90 <= r.south && r.south < r.north && r.north <= 90
  return Number.isInteger(r.srid) && /^32[67](0[1-9]|[1-5]\d|60)$/.test(String(r.srid))
    && r.width <= 12000 && r.height <= 12000
    && [10, 20, 30].includes(cellSize(r)) && r.north - r.south === cellSize(r) * r.height
}

export function cellLocation(prepared: string, column: number, row: number, signal: AbortSignal) {
  return request<Coordinate>(path(prepared) + '/location?' + new URLSearchParams({
    column: String(column), row: String(row),
  }), { signal }, data => Number.isFinite(data.longitude) && Number.isFinite(data.latitude))
}

function validMetadata(item: Metadata, type: string) {
  if (!item || !isUuid(item.artifactId) || item.type !== type) return false
  if (item.sizeBytes !== undefined && (!Number.isSafeInteger(item.sizeBytes) || item.sizeBytes < 0)) return false
  const base = path(item.artifactId)
  if (type === 'THRESHOLD_REPORT') return item.thresholdReportUrl === base + '/threshold-report'
    && !item.raster && !item.previewUrl && !item.profileUrl && !item.bundleUrl
  if (type === 'RESULT_BUNDLE') return item.bundleUrl === base + '/bundle'
  if (type === 'SPECTRAL_PROFILE') return item.profileUrl === base + '/profile' && !item.raster
  const r = item.raster
  return item.profileUrl == null && !!r && validGrid(r)
    && (item.quality === undefined || type === 'SOURCE_RASTER' && !!item.quality
      && Object.values(item.quality).every(s => validQuality(s, r.width * r.height)))
    && (r.bandNames == null || Array.isArray(r.bandNames) && r.bandNames.every(name => typeof name === 'string'))
    && (item.previewUrl === null || item.previewUrl === base + '/preview')
}

export async function expand(output: Output, signal: AbortSignal): Promise<Record<string, Metadata>> {
  const item = await request<Metadata>(path(output.artifactId), { signal }, data =>
    data.artifactId === output.artifactId && validMetadata(data, output.type))
  if (item.type !== 'RESULT_BUNDLE') return { [item.type]: item }
  const { ndvi, ndwi, profile } = await request<Bundle>(item.bundleUrl!, { signal }, data =>
    validMetadata(data.ndvi, 'DERIVED_RASTER') && validMetadata(data.ndwi, 'DERIVED_RASTER')
    && validMetadata(data.profile, 'SPECTRAL_PROFILE'))
  return { ndvi, ndwi, profile }
}

export function getProfile(url: string, signal: AbortSignal) {
  return request<Profile>(url, { signal }, data =>
    isUuid(data.preparedRasterId) && Number.isFinite(data.coordinate?.longitude)
    && Number.isFinite(data.coordinate?.latitude) && Number.isInteger(data.pixel?.column)
    && data.pixel.column >= 0 && Number.isInteger(data.pixel?.row) && data.pixel.row >= 0 && Array.isArray(data.bands) && data.bands.length > 0
    && data.bands.every(band => band && typeof band.name === 'string'
      && (band.value === null || Number.isFinite(band.value))),
  )
}

export async function sample(preparedRasterId: string, point: Coordinate, signal: AbortSignal) {
  const created = await request<Output & { profileUrl: string }>('/api/analysis/spectral-profile', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, signal,
    body: JSON.stringify({ preparedRasterId, ...point }),
  }, data => isUuid(data.artifactId) && data.type === 'SPECTRAL_PROFILE'
    && data.profileUrl === path(data.artifactId) + '/profile')
  const profile = await getProfile(created.profileUrl, signal)
  if (profile.preparedRasterId !== preparedRasterId) throw new Error('Unexpected profile source.')
  if (profile.coordinate.longitude !== point.longitude || profile.coordinate.latitude !== point.latitude) {
    throw new Error('Unexpected profile location.')
  }
  return profile
}

export type IndexPixel = { column: number, row: number, band: string, value: number | null }
export type Statistics = {
  band: string, valid: number, missing: number, min: number | null, mean: number | null,
  max: number | null, histogram: number[]
}
export type GridValues = {
  band: string
  width: number
  height: number
  srid: number
  west: number
  east: number
  south: number
  north: number
  values: (number | null)[]
}

export function indexPixel(id: string, point: Coordinate, signal: AbortSignal) {
  const query = new URLSearchParams({ longitude: String(point.longitude), latitude: String(point.latitude) })
  return request<IndexPixel>(path(id) + '/pixel?' + query, { signal }, data =>
    typeof data.band === 'string' && Number.isInteger(data.column) && Number.isInteger(data.row)
    && (data.value === null || Number.isFinite(data.value)))
}

export function statistics(id: string, signal: AbortSignal) {
  return request<Statistics>(path(id) + '/statistics', { signal }, data =>
    typeof data.band === 'string' && Number.isSafeInteger(data.valid) && Number.isSafeInteger(data.missing)
    && [data.min, data.mean, data.max].every(n => data.valid ? Number.isFinite(n) : n === null)
    && Array.isArray(data.histogram) && data.histogram.every(n => Number.isSafeInteger(n) && n >= 0)
    && data.histogram.reduce((total, n) => total + n, 0) === data.valid)
}

export type RasterWindow = { column: number, row: number, width: number, height: number }

export function windowQuery(area: RasterWindow) {
  return new URLSearchParams({
    column: String(area.column), row: String(area.row), width: String(area.width), height: String(area.height),
  }).toString()
}

export function largeGrid(raster?: Raster | null): raster is Raster {
  return !!raster && raster.srid !== 4326 && (raster.width > 512 || raster.height > 512)
}

export function rasterValues(id: string, signal: AbortSignal, grid?: Raster | null, area?: RasterWindow) {
  const view = area ?? (largeGrid(grid) ? { column: 0, row: 0, width: grid.width, height: grid.height } : null)
  const url = path(id) + '/values' + (view ? '?' + windowQuery(view) : '')
  const scale = view ? Math.min(1, 512 / Math.max(view.width, view.height)) : 1
  // Windows retain their full source extent even when the display grid is reduced.
  // A small unwindowed response must match the complete layer, including WGS 84 bounds.
  return request<GridValues>(url, { signal }, data =>
    typeof data.band === 'string' && !!data.band.trim()
    && (grid?.bandNames == null || grid.bandNames.length === 1 && data.band === grid.bandNames[0])
    && (view && grid
      ? data.srid === grid.srid && data.west === grid.west + view.column * cellSize(grid) && data.north === grid.north - view.row * cellSize(grid)
        && data.east === data.west + view.width * cellSize(grid) && data.south === data.north - view.height * cellSize(grid)
        && data.width === Math.max(1, Math.round(view.width * scale))
        && data.height === Math.max(1, Math.round(view.height * scale))
      : !view && validGrid(data) && data.width * data.height <= 262144 && (!grid || sameGrid(data, grid)))
    && Array.isArray(data.values) && data.values.length === data.width * data.height
    && data.values.every(v => v === null || Number.isFinite(v)))
}
