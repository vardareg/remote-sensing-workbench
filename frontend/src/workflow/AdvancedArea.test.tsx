import { renderToStaticMarkup } from 'react-dom/server'
import { expect, it } from 'vitest'
import type { Detail } from '../api/library'
import type { Product } from '../api/products'
import { AdvancedArea } from './AdvancedArea'
import { areaKey } from './operations'
import { areaSelection, fullTile, type Region } from './region'

const sentinel: Product = {
  version: 1, acquiredAt: '2025-05-26T08:55:59.024Z', granule: 'L2A_T35SMC_A042933_20250526T090414',
  productId: 'S2B_MSIL2A_20250526T085559_N0511_R007_T35SMC_20250526T112954.SAFE',
  baseline: '05.11', tileTime: '2025-05-26T09:09:47.790535Z', gdalVersion: '3.13.3',
  previewBand: 'TCI', qualityClasses: {}, limitations: {},
  grids: [10, 20, 60].map(metres => ({
    metres, epsg: 32635, transform: [399960, metres, 0, 4300020, 0, -metres],
    width: 109800 / metres, height: 109800 / metres, noData: 0, bands: [],
  })),
}

function source(product: Product) {
  const image: Detail = {
    item: { itemId: 'earlier', uploadId: 'satellite', displayName: 'Test', sizeBytes: 1, createdAt: product.acquiredAt,
      inspectionState: 'READY', errorCode: null, kind: 'UPLOADED_PRODUCT' },
    product, raster: null, analyses: [], reasons: {}, projectCount: 0, duplicateItemId: null,
  }
  return { image, loading: false, retry: () => {} }
}

const coarse = { epsg: 32635, west: 468309, north: 4241431, east: 468311, south: 4241429 }
const fine = { epsg: 32635, west: 467320, north: 4242420, east: 467329, south: 4242411 }
const shape = '468309 4241431,468311 4241431,468311 4241429,468309 4241429'
function check(area: Region, analyses: string[], error?: string, product = sentinel) {
  const html = renderToStaticMarkup(<AdvancedArea source={source(product)} analyses={analyses}
    paired initial={area} close={() => {}} />)
  expect(html).toContain(error ?? '1 × 1 cell')
  expect(html).toMatch(error ? /<button[^>]+disabled=""[^>]*>Apply area/ : /<button[^>]+class="primary">Apply area/)
}

it.each(['NDMI', 'NBR'])('evaluates %s and its threshold on the 20 m grid', operation => {
  const keys = ['band-math/' + operation, areaKey]
  check(coarse, keys)
  check(fine, keys, '20 m cell centre')
  check(fine, ['band-math/NDVI'])
  check(coarse, ['band-math/NDWI'], '10 m cell centre')
  check(coarse, [...keys, 'band-math/NDVI'], '10 m cell centre')
  check(fine, [...keys, 'band-math/NDVI'], '20 m cell centre')
  check({ ...coarse, polygon: shape }, [...keys, 'band-math/NDVI'], '10 m cell centre')
})

it('keeps one native 20 m centre at the recorded Urla location for both shapes', () => {
  for (const region of [coarse, { ...coarse, polygon: shape }]) {
    const result = areaSelection(sentinel, ['band-math/NDMI'], region, sentinel)
    expect(result.grid.metres).toBe(20)
    expect(result.main).toMatchObject({ column: 3417, row: 2929, cells: 1, width: 1, height: 1 })
    expect(result.error).toBeUndefined()
  }
})

it('does not replace invalid bounds when the new reference uses a different UTM zone', () => {
  const other = { ...sentinel, grids: sentinel.grids.map(grid => ({ ...grid, epsg: 32636 })) }
  const frozen = Object.freeze({ ...coarse, polygon: shape })
  expect(areaSelection(other, ['band-math/NBR'], frozen, sentinel).error).toMatch(/32635.*20 m.*32636/)
  expect(areaSelection(sentinel, ['band-math/NBR'], frozen, other).error).toBeUndefined()
})

it('compares the earlier centres with the later footprint, including polygon edges', () => {
  const shifted = (west: number) => ({
    ...sentinel, grids: sentinel.grids.map(g => ({ ...g, transform: [west, ...g.transform.slice(1)] })),
  })
  const keys = ['band-math/NBR']
  expect(areaSelection(sentinel, keys, coarse, shifted(468310)).error).toBeUndefined()
  expect(areaSelection(sentinel, keys, coarse, shifted(468311)).error).toMatch(/20 m.*both dates/)
  expect(areaSelection(sentinel, keys, fullTile(sentinel.grids[0]), shifted(468311)).error).toBeUndefined()
  const area = { ...coarse, east: 468335, south: 4241404 }
  const triangle = { ...area, polygon: '468309 4241431,468335 4241404,468309 4241404' }
  expect(areaSelection(sentinel, keys, area, shifted(468320)).error).toBeUndefined()
  expect(areaSelection(sentinel, keys, triangle, shifted(468320)).error).toMatch(/20 m.*both dates/)
})

it('keeps the 30 m Landsat grid for mixed visible and shortwave indices', () => {
  const landsat: Product = {
    ...sentinel, version: 2, productId: 'LC08_L2SP_181033_20250526_20250528_02_T1',
    grids: [{ ...sentinel.grids[0], width: 7751, height: 7871, metres: 30,
      transform: [353985, 30, 0, 4423815, 0, -30] }],
  }
  const keys = ['band-math/NDVI', 'band-math/NDMI', 'band-math/NBR']
  const one = { epsg: 32635, west: 465329, north: 4244401, east: 465331, south: 4244399 }
  check(one, keys, undefined, landsat)
  check(fine, keys, '30 m cell centre', landsat)
})
