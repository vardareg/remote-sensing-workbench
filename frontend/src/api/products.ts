import type { Item } from './library'

export type ProductBand = {
  code: string
  role: 'SCENE_CLASSIFICATION' | 'BOA' | 'SR' | 'QA_PIXEL' | 'QA_RADSAT'
  unit: 'class' | 'DN' | 'bits'
  offset: number | null
  quantification: number | null
  bytes: number
  sha3: string | null
  sha512?: string
  multiplier?: number
  additive?: number
}

export type ProductGrid = {
  metres: number
  epsg: number
  transform: number[]
  width: number
  height: number
  noData: number
  bands: ProductBand[]
}

export type Product = {
  version: 1 | 2
  productId: string
  granule: string
  baseline: string
  acquiredAt: string
  tileTime: string
  gdalVersion: string
  previewBand: 'TCI' | 'B04' | 'SR_B4'
  qualityClasses: Record<string, string>
  grids: ProductGrid[]
  limitations: Record<string, string>
}

export type Coverage = { west: number, south: number, east: number, north: number }

function validBand(band: ProductBand) {
  return band && Number.isSafeInteger(band.bytes) && band.bytes > 0 && /^[0-9a-f]{64}$/.test(band.sha3 ?? '')
    && (band.code === 'SCL'
      ? band.role === 'SCENE_CLASSIFICATION' && band.unit === 'class' && band.offset === null && band.quantification === null
      : /^B(0[1-9]|8A|11|12)$/.test(band.code) && band.role === 'BOA' && band.unit === 'DN'
        && Number.isSafeInteger(band.offset) && Number.isSafeInteger(band.quantification) && band.quantification! > 0)
}

const nativeCodes = [
  ['B02', 'B03', 'B04', 'B08'],
  ['B05', 'B06', 'B07', 'B8A', 'B11', 'B12', 'SCL'],
  ['B01', 'B09'],
]

function validGrid(grid: ProductGrid, i: number, grids: ProductGrid[]) {
  if (!grid || grid.metres !== [10, 20, 60][i] || !Number.isInteger(grid.epsg)
    || !/^32[67](0[1-9]|[1-5]\d|60)$/.test(String(grid.epsg)) || grid.epsg !== grids[0].epsg
    || grid.width !== 109800 / grid.metres || grid.height !== grid.width || grid.noData !== 0
    || !Array.isArray(grid.transform) || grid.transform.length !== 6 || !grid.transform.every(Number.isFinite)
    || !Array.isArray(grid.bands) || !grid.bands.every(validBand)) return false
  const [x, dx, rx, y, ry, dy] = grid.transform
  return x === grids[0].transform[0] && y === grids[0].transform[3]
    && dx === grid.metres && dy === -dx && rx === 0 && ry === 0
    && grid.bands.every(band => nativeCodes[i].includes(band.code))
    && new Set(grid.bands.map(band => band.code)).size === grid.bands.length
}

function labels(map: Record<string, string>) {
  return map && typeof map === 'object' && !Array.isArray(map) && Object.values(map).every(v => typeof v === 'string')
}

function validSentinel(product: Product, acquisition: string) {
  return product && product.version === 1 && /^S2[ABC]_MSIL2A_.+\.SAFE$/.test(product.productId)
    && /^L2A_T\d{2}[A-Z]{3}_/.test(product.granule) && /^\d{2}\.\d{2}$/.test(product.baseline)
    && product.acquiredAt === acquisition && Number.isFinite(Date.parse(product.tileTime))
    && typeof product.gdalVersion === 'string' && ['TCI', 'B04'].includes(product.previewBand)
    && labels(product.qualityClasses) && Object.keys(product.qualityClasses).length === 12
    && Array.from({ length: 12 }, (_, id) => product.qualityClasses[id]).every(label => /^SC_[A-Z_]+$/.test(label))
    && labels(product.limitations)
    && Array.isArray(product.grids) && product.grids.length === 3 && product.grids.every(validGrid)
    && ['B04', 'B08'].every(code => product.grids[0].bands.some(b => b.code === code))
    && product.grids[1].bands.some(b => b.code === 'SCL')
}

function validLandsat(product: Product, acquisition: string) {
  const grid = product.grids?.[0]
  if (!grid || !Array.isArray(product.grids) || product.grids.length !== 1 || grid.metres !== 30 || grid.noData !== 0
    || ![grid.width, grid.height].every(n => Number.isInteger(n) && n > 0 && n <= 12000)
    || !Number.isInteger(grid.epsg) || !/^32[67](0[1-9]|[1-5]\d|60)$/.test(String(grid.epsg))
    || !Array.isArray(grid.transform) || grid.transform.length !== 6 || !grid.transform.every(Number.isInteger)
    || !Array.isArray(grid.bands) || !grid.bands.every(b => b && Number.isSafeInteger(b.bytes) && b.bytes > 0
      && /^[a-f0-9]{128}$/.test(b.sha512 ?? '') && b.offset === null && b.quantification === null
      && (/^SR_B[1-7]$/.test(b.code)
        ? b.role === 'SR' && b.unit === 'DN' && b.multiplier === 0.0000275 && b.additive === -0.2
        : ['QA_PIXEL', 'QA_RADSAT'].includes(b.code) && b.role === b.code && b.unit === 'bits'
          && b.multiplier == null && b.additive == null))) return false
  const codes = new Set(grid.bands.map(b => b.code))
  const [, dx, rx, , ry, dy] = grid.transform
  return dx === 30 && dy === -30 && rx === 0 && ry === 0 && codes.size === grid.bands.length
    && ['SR_B4', 'SR_B5', 'QA_PIXEL', 'QA_RADSAT'].every(code => codes.has(code))
    && /^LC0[89]_L2S[PR]_\d{6}_\d{8}_\d{8}_02_T[12]$/.test(product.productId)
    && product.granule === product.productId.split('_')[2] && product.previewBand === 'SR_B4'
    && product.acquiredAt === acquisition && product.tileTime === acquisition
    && typeof product.gdalVersion === 'string' && /^LPGS_[\d.]+ \/ LaSRC_[\d.]+$/.test(product.baseline)
    && labels(product.qualityClasses) && labels(product.limitations)
    && codes.has('SR_B3') === !product.limitations.NDWI
}

export const productReader = (product: Product) => product.version === 2 ? 'landsat-c2-l2' : 'sentinel2-l2a'

export function productName(id?: string) {
  return id?.startsWith('LC0') ? 'Landsat ' + id[3] + ' C2 ' + id.split('_')[1] : 'Sentinel-2 L2A'
}

export function sceneCode(product: Product) {
  return product.version === 2 ? 'WRS ' + product.granule.slice(0, 3) + '/' + product.granule.slice(3)
    : 'Tile ' + product.granule.split('_')[1]
}

export function credit(product: Product) {
  return product.version === 2 ? 'Landsat image courtesy of the U.S. Geological Survey'
    : 'Contains modified Copernicus Sentinel data (' + product.acquiredAt.slice(0, 4) + ')'
}

export function validProduct(product: Product, bounds: Coverage, acquisition: string) {
  return product && (product.version === 2 ? validLandsat(product, acquisition) : validSentinel(product, acquisition))
    && bounds && [bounds.west, bounds.south, bounds.east, bounds.north].every(Number.isFinite)
    && bounds.west >= -180 && bounds.east <= 180 && bounds.west < bounds.east
    && bounds.south >= -90 && bounds.north <= 90 && bounds.south < bounds.north
}

export function productStatus(item: Item) {
  switch (item.inspectionState) {
    case 'PENDING': return 'Inspecting package'
    case 'UNSUPPORTED': return 'Unsupported package'
    case 'ERROR': return 'Inspection failed'
    case 'READY': return 'Package ready'
  }
}
