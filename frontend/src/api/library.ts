import { ApiError, request } from './platform'
import { isUuid } from './jobs'
import { validProduct, type Coverage, type Product } from './products'
import type { Raster } from './results'

export type Analysis = 'NDVI' | 'NDWI'
export type Item = {
  itemId: string
  uploadId: string
  displayName: string
  createdAt: string
  sizeBytes: number
  kind?: 'UPLOADED_GEOTIFF' | 'UPLOADED_PRODUCT'
  productId?: string
  acquiredAt?: string | null
  inspectionState: 'PENDING' | 'READY' | 'UNSUPPORTED' | 'ERROR'
  errorCode: string | null
}
export type Detail = {
  supportedOperations?: string[]
  operationReasons?: Record<string,string>
  item: Item
  product?: Product | null
  coverage?: Coverage | null
  archiveSha256?: string | null
  raster: (Raster & { bandNames: string[] }) | null
  analyses: Analysis[]
  reasons: Partial<Record<Analysis, string>>
  projectCount: number
  duplicateItemId: string | null
}
export function pairIssue(first?: Detail, second?: Detail) {
  if (!first?.product || !second?.product) return 'Choose two ready Level-2 products.'
  if (first.product.version !== second.product.version) return 'Choose products from the same satellite family.'
  if (first.product.acquiredAt.slice(0, 10) === second.product.acquiredAt.slice(0, 10)) return 'Choose different acquisition dates.'
  if (first.coverage && second.coverage) {
    const a = first.coverage, b = second.coverage
    if (a.west >= b.east || a.east <= b.west || a.south >= b.north || a.north <= b.south)
      return 'The product footprints do not overlap.'
  }
}

export function indices(detail: Detail) {
  return detail.supportedOperations?.filter(k => k.startsWith('band-math/')).map(k => k.split('/')[1])
    ?? detail.analyses
}

export function indexReasons(detail: Detail): Record<string, string> {
  return detail.operationReasons ? Object.fromEntries(Object.entries(detail.operationReasons)
    .filter(([key]) => key.startsWith('band-math/')).map(([key, reason]) => [key.split('/')[1], reason]))
    : { ...detail.product?.limitations, ...detail.reasons }
}

export type Page<T> = { items: T[], nextCursor: string | null }

const root = '/api/library'
const path = (id: string) => root + '/' + encodeURIComponent(id)
export type StretchMode = 'band' | 'shared'
export type BandPreviewSpec =
  | { mode: 'single', band: string, stretch?: StretchMode }
  | { mode: 'composite', r: string, g: string, b: string, stretch?: StretchMode }

export function appendPreviewQuery(base: string, spec?: BandPreviewSpec) {
  if (!spec) return base
  const params = spec.mode === 'single'
    ? new URLSearchParams({ band: spec.band })
    : new URLSearchParams({ r: spec.r, g: spec.g, b: spec.b })
  if (spec.stretch === 'shared') params.set('stretch', 'shared')
  return `${base}?${params.toString()}`
}

export const previewUrl = (id: string, spec?: BandPreviewSpec) =>
  appendPreviewQuery(path(id) + '/preview', spec)

function validItem(item: Item) {
  return item && isUuid(item.itemId) && isUuid(item.uploadId)
    && (item.productId === undefined || typeof item.productId === 'string')
    && typeof item.displayName === 'string' && !!item.displayName.trim()
    && Number.isFinite(Date.parse(item.createdAt))
    && Number.isSafeInteger(item.sizeBytes) && item.sizeBytes >= 0
    && (item.kind === undefined || item.kind === 'UPLOADED_GEOTIFF' || item.kind === 'UPLOADED_PRODUCT')
    && (item.kind === 'UPLOADED_PRODUCT' && item.inspectionState === 'READY'
      ? typeof item.acquiredAt === 'string' && Number.isFinite(Date.parse(item.acquiredAt))
      : item.acquiredAt == null)
    && (['READY', 'UNSUPPORTED', 'ERROR'].includes(item.inspectionState)
      || (item.kind === 'UPLOADED_PRODUCT' && item.inspectionState === 'PENDING'))
    && (['READY', 'PENDING'].includes(item.inspectionState) ? item.errorCode === null : typeof item.errorCode === 'string')
}

function validDetail(detail: Detail) {
  const { item, raster, analyses, reasons, projectCount, duplicateItemId } = detail
  if (detail.supportedOperations !== undefined && (!Array.isArray(detail.supportedOperations)
    || !detail.supportedOperations.every(key => typeof key === 'string' && key.split('/').length === 2)
    || !detail.operationReasons || typeof detail.operationReasons !== 'object' || Array.isArray(detail.operationReasons)
    || !Object.values(detail.operationReasons).every(reason => typeof reason === 'string'))) return false
  if (!validItem(item) || !Array.isArray(analyses) || !analyses.every(a => a === 'NDVI' || a === 'NDWI')
    || !reasons || typeof reasons !== 'object' || !Object.values(reasons).every(v => typeof v === 'string')
    || !Number.isSafeInteger(projectCount) || projectCount < 0
    || !(duplicateItemId === null || isUuid(duplicateItemId))) return false
  if (item.kind === 'UPLOADED_PRODUCT') {
    if (raster !== null || !detail.archiveSha256 || !/^[0-9a-f]{64}$/.test(detail.archiveSha256)) return false
    if (item.inspectionState !== 'READY') return detail.product === null && detail.coverage === null
      && !analyses.length && !detail.supportedOperations?.length
    return !!detail.product && !!detail.coverage && !!item.acquiredAt
      && (!item.productId || item.productId === detail.product.productId)
      && validProduct(detail.product, detail.coverage, item.acquiredAt)
      && (!analyses.includes('NDWI') || detail.product.grids[0].bands.some(b => b.code === (detail.product?.version === 2 ? 'SR_B3' : 'B03')))
      && (detail.supportedOperations ?? []).every(key => {
        if (key !== 'band-math/NDMI' && key !== 'band-math/NBR') {
          return !key.startsWith('band-math/') || analyses.some(id => key === 'band-math/' + id)
        }
        const moisture = key === 'band-math/NDMI'
        const landsat = detail.product!.version === 2
        const grid = detail.product!.grids.find(g => g.metres === (landsat ? 30 : 20))
        const pair = landsat ? ['SR_B5', moisture ? 'SR_B6' : 'SR_B7'] : ['B8A', moisture ? 'B11' : 'B12']
        return pair.every(code => grid?.bands.some(b => b.code === code))
      })
  }
  if (detail.product != null || detail.coverage != null || detail.archiveSha256 != null) return false
  if (item.inspectionState !== 'READY') return raster === null && analyses.length === 0
  return raster?.srid === 4326 && Number.isInteger(raster.width) && raster.width > 0
    && Number.isInteger(raster.height) && raster.height > 0
    && [raster.west, raster.south, raster.east, raster.north].every(Number.isFinite)
    && raster.west < raster.east && raster.south < raster.north
    && Array.isArray(raster.bandNames) && raster.bandNames.length >= 2
    && raster.bandNames.every(name => typeof name === 'string')
}

export function registerImage(uploadId: string, signal?: AbortSignal) {
  return request<Detail>(root, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ uploadId }), signal,
  }, data => validDetail(data) && data.item.kind !== 'UPLOADED_PRODUCT' && data.item.uploadId === uploadId)
}

export function productByUpload(upload: string, signal: AbortSignal) {
  return request<Detail>(root + '/by-upload/' + encodeURIComponent(upload), { signal },
    data => validPackage(data) && data.item.uploadId === upload && data.item.inspectionState === 'READY')
}

export function deleteUpload(id: string, signal: AbortSignal) {
  return request<{ itemId: string }>(path(id), { method: 'DELETE', signal }, deleted => deleted.itemId === id)
}

export function getImage(id: string, signal?: AbortSignal) {
  return request<Detail>(path(id), { signal }, data => validDetail(data) && data.item.itemId === id)
}

export function listImages(filters: Partial<Record<'q' | 'band' | 'from' | 'to' | 'cursor' | 'limit', string>>, signal?: AbortSignal) {
  return request<Page<Item>>(root + '?' + new URLSearchParams(filters), { signal }, data =>
    Array.isArray(data.items) && data.items.every(validItem)
    && (data.nextCursor === null || typeof data.nextCursor === 'string'))
}

// Search subsequent catalogue pages when this page has no compatible acquisition.
export async function listSecondDates(first: Detail, filters: Parameters<typeof listImages>[0], signal: AbortSignal): Promise<Page<Item>> {
  let cursor = filters.cursor
  for (;;) {
    const page = await listImages({ ...filters, band: filters.band || (first.product?.version === 2 ? 'SR_B4' : 'B04'), ...(cursor ? { cursor } : {}) }, signal)
    const candidates = page.items.filter(item => item.kind === 'UPLOADED_PRODUCT' && item.inspectionState === 'READY'
      && item.acquiredAt?.slice(0, 10) !== first.product?.acquiredAt.slice(0, 10))
    const details = await Promise.all(candidates.map(item => getImage(item.itemId, signal)))
    const items = details.filter(detail => !pairIssue(first, detail)).map(detail => detail.item)
    if (items.length || !page.nextCursor) return { items, nextCursor: page.nextCursor }
    cursor = page.nextCursor
  }
}

function validPackage(detail: Detail) {
  return validDetail(detail) && detail.item.kind === 'UPLOADED_PRODUCT'
}

export function uploadProduct(file: File, requestId: string, signal: AbortSignal) {
  return request<Detail>(root + '/products?' + new URLSearchParams({ requestId, name: file.name }), {
    method: 'POST', headers: { 'Content-Type': /\.tar$/i.test(file.name) ? 'application/x-tar' : 'application/zip' }, body: file, signal,
  }, data => validPackage(data) && data.item.sizeBytes === file.size && data.item.displayName === file.name).catch(async cause => {
    if (signal.aborted || (cause instanceof ApiError && cause.status < 500)) throw cause
    const saved = await productRequest(requestId, signal).catch(() => { throw cause })
    if (saved.item.displayName !== file.name || saved.item.sizeBytes !== file.size) throw cause
    return saved
  })
}

export function productRequest(requestId: string, signal: AbortSignal) {
  return request<Detail>(root + '/products/requests/' + encodeURIComponent(requestId), { signal }, validPackage)
}

export function retryProduct(id: string, signal: AbortSignal) {
  return request<Detail>(path(id) + '/inspection', { method: 'POST', signal },
    data => validPackage(data) && data.item.itemId === id)
}
