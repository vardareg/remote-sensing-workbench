import { afterEach, expect, it, vi } from 'vitest'
import { getImage, listImages, productRequest, registerImage, retryProduct, uploadProduct } from './library'

afterEach(() => vi.unstubAllGlobals())

const itemId = '00000000-0000-4000-8000-000000000001'
const uploadId = '00000000-0000-4000-8000-000000000002'
const requestId = '00000000-0000-4000-8000-000000000003'
const acquiredAt = '2025-05-26T08:55:59.024Z'
const item = {
  itemId, uploadId, displayName: 'coast & sea.zip', sizeBytes: 12, createdAt: '2026-12-27T00:00:00Z',
  inspectionState: 'PENDING', errorCode: null, kind: 'UPLOADED_PRODUCT', acquiredAt: null,
}
const pending = {
  item, product: null, coverage: null, raster: null, projectCount: 0, duplicateItemId: null,
  archiveSha256: '0'.repeat(64), analyses: [], reasons: {}, supportedOperations: [], operationReasons: {},
}

function ready() {
  const grids = [10, 20, 60].map(metres => ({
    metres, epsg: 32635, transform: [399960, metres, 0, 4300020, 0, -metres],
    width: 109800 / metres, height: 109800 / metres, noData: 0,
    bands: (metres === 10 ? ['B04', 'B08'] : metres === 20 ? ['SCL'] : ['B01']).map(code => ({
      code, role: code === 'SCL' ? 'SCENE_CLASSIFICATION' : 'BOA', unit: code === 'SCL' ? 'class' : 'DN',
      quantification: code === 'SCL' ? null : 10000, offset: code === 'SCL' ? null : -1000,
      bytes: 1234, sha3: '1'.repeat(64),
    })),
  }))
  return {
    ...pending, item: { ...item, acquiredAt, inspectionState: 'READY' },
    product: {
      version: 1, acquiredAt, granule: 'L2A_T35SMC_A042933_20250526T090414',
      productId: 'S2B_MSIL2A_20250526T085559_N0511_R007_T35SMC_20250526T112954.SAFE',
      baseline: '05.11', tileTime: '2025-05-26T09:09:47.790535Z', gdalVersion: '3.13.3',
      previewBand: 'TCI', grids, limitations: {}, qualityClasses: Object.fromEntries(Array.from({ length: 12 }, (_, id) => [id, 'SC_TEST'])),
    },
    coverage: { west: 25.8, east: 27.1, south: 37.8, north: 38.9 },
  }
}

it('sends the raw file and recovers the same pending record by request ID', async () => {
  const send = vi.fn().mockImplementation(() => Promise.resolve(Response.json(pending)))
  vi.stubGlobal('fetch', send)
  const file = new File([new Uint8Array(item.sizeBytes)], item.displayName)
  const { signal } = new AbortController()
  expect(await uploadProduct(file, requestId, signal)).toEqual(pending)
  expect(send.mock.calls[0][0]).toBe('/api/library/products?requestId=' + requestId + '&name=coast+%26+sea.zip')
  expect(send.mock.calls[0][1].body).toBe(file)
  expect(await productRequest(requestId, signal)).toEqual(pending)
  expect(await retryProduct(itemId, signal)).toEqual(pending)
  await expect(registerImage(uploadId, signal)).rejects.toThrow('Unexpected response')
})

it('accepts product details without synthesizing a GeoTIFF raster', async () => {
  const detail = ready()
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(detail)))
  expect(await getImage(itemId)).toEqual(detail)
})

it('rejects contradictory states, unsafe grids, missing members and mixed types', async () => {
  const detail = ready()
  const invalidGrid = ready()
  invalidGrid.product.grids[1].transform[3]++
  const swapped = ready()
  swapped.product.grids[2].bands[0].code = 'B04'
  const missing = ready()
  missing.product.grids[0].bands.pop()
  for (const value of [
    { ...pending, item: { ...item, kind: 'UPLOADED_GEOTIFF' } },
    { ...pending, item: detail.item }, { ...detail, item }, { ...detail, raster: {} },
    { ...detail, coverage: { ...detail.coverage, east: 399960 } },
    { ...detail, archiveSha256: 'bad' }, { ...detail, supportedOperations: ['band-math/NDVI'] },
    { ...detail, product: { ...detail.product, qualityClasses: {} } },
    invalidGrid, missing, swapped,
  ]) {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(value)))
    await expect(getImage(itemId)).rejects.toThrow('Unexpected response')
  }
})

it('accepts pending and terminal list states with separate diagnostics', async () => {
  const items = [item, ready().item, ...['UNSUPPORTED', 'ERROR'].map(inspectionState => ({
    ...item, inspectionState, errorCode: 'INVALID_ZIP',
  }))]
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ items, nextCursor: null })))
  expect((await listImages({})).items).toEqual(items)
})

it('permits water analysis only with a native green band', async () => {
  const detail = { ...ready(), analyses: ['NDVI', 'NDWI'], supportedOperations: ['band-math/NDVI', 'band-math/NDWI'] }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(detail)))
  await expect(getImage(itemId)).rejects.toThrow('Unexpected response')
  const grid = detail.product.grids[0]
  grid.bands.push({ ...grid.bands[0], code: 'B03' })
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(detail)))
  await expect(getImage(itemId)).resolves.toEqual(detail)
})

it('keeps the Landsat upload on the archive route and requires both QA layers and 30 m calibration', async () => {
  const name = 'scene.tar'
  const receipt = { ...pending, item: { ...item, displayName: name } }
  const send = vi.fn().mockResolvedValueOnce(Response.json(receipt))
  vi.stubGlobal('fetch', send)
  await uploadProduct(new File([new Uint8Array(item.sizeBytes)], name), requestId, new AbortController().signal)
  expect(send.mock.calls[0][1].headers['Content-Type']).toBe('application/x-tar')
  const bands = ['SR_B3', 'SR_B4', 'SR_B5', 'QA_PIXEL', 'QA_RADSAT'].map(code => ({
    code, bytes: 100, sha512: 'e'.repeat(128), sha3: null, offset: null, quantification: null,
    ...(code.startsWith('QA') ? { role: code, unit: 'bits' }
      : { role: 'SR', unit: 'DN', multiplier: .0000275, additive: -.2 }),
  }))
  const productId = 'LC09_L2SP_181033_20250916_20250917_02_T1'
  const stamp = '2025-09-16T08:52:35.579595Z'
  const grid = { width: 7751, height: 7871, metres: 30, epsg: 32635, noData: 0, transform: [352485, 30, 0, 4423815, 0, -30], bands }
  const detail = { ...ready(), analyses: ['NDVI', 'NDWI'],
    item: { ...ready().item, productId, acquiredAt: stamp, displayName: name },
    product: { version: 2, productId, granule: '181033', baseline: 'LPGS_16.5.0 / LaSRC_1.6.0',
      acquiredAt: stamp, tileTime: stamp, gdalVersion: '3.13.3', previewBand: 'SR_B4', grids: [grid],
      limitations: {}, qualityClasses: { 0: 'Fill', 7: 'Water' } },
  }
  send.mockResolvedValueOnce(Response.json(detail))
  await expect(getImage(itemId)).resolves.toEqual(detail)
  for (const change of [{ metres: 10 }, { bands: bands.slice(0, 4) }, { bands: bands.slice(1) },
    { bands: bands.map(b => ({ ...b, additive: 0 })) }, { transform: [352485, 30, 0, 4423815, 1, -30] }]) {
    send.mockResolvedValueOnce(Response.json({ ...detail, product: { ...detail.product, grids: [{ ...grid, ...change }] } }))
    await expect(getImage(itemId)).rejects.toThrow('Unexpected response')
  }
})

it('checks the narrow NIR and individual native SWIR roles without expanding legacy analyses', async () => {
  const detail = { ...ready(), analyses: ['NDVI'], supportedOperations: ['band-math/NDVI', 'band-math/NBR'],
    operationReasons: { 'band-math/NDMI': 'Missing B11 at 20 m' } }
  const send = vi.fn().mockImplementation(() => Promise.resolve(Response.json(detail)))
  vi.stubGlobal('fetch', send)
  const [visible, coarse] = detail.product.grids
  coarse.bands.push({ ...visible.bands[0], code: 'B12' })
  await expect(getImage(itemId)).rejects.toThrow('Unexpected response')
  coarse.bands.push({ ...visible.bands[0], code: 'B8A' })
  await expect(getImage(itemId)).resolves.toEqual(detail)
  detail.supportedOperations.push('band-math/NDMI')
  await expect(getImage(itemId)).rejects.toThrow('Unexpected response')
})
