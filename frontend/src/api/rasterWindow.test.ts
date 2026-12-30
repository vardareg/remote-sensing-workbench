import { afterEach, expect, it, vi } from 'vitest'
import { rasterValues, validGrid } from './results'

const tile = { width: 10980, height: 10980, srid: 32635, west: 399960, east: 509760, north: 4300020, south: 4190220 }
const signal = new AbortController().signal
afterEach(() => vi.unstubAllGlobals())

it('uses a bounded overview for the native tile and verifies the display size', async () => {
  expect(validGrid(tile)).toBe(true)
  const overview = { ...tile, band: 'NDVI', width: 512, height: 512, values: Array(512 * 512).fill(null) }
  const send = vi.fn().mockResolvedValueOnce(Response.json(overview))
  vi.stubGlobal('fetch', send)
  const result = await rasterValues('index', signal, tile)
  expect(send.mock.calls[0][0]).toBe('/api/artifacts/index/values?column=0&row=0&width=10980&height=10980')
  expect(result.values).toHaveLength(262144)
})

it('checks partial window edges, samples and nulls against the requested source rectangle', async () => {
  const area = { column: 10978, row: 10979, width: 2, height: 1 }
  const response = { ...tile, width: 2, height: 1, west: 509740, north: 4190230, band: 'NDWI', values: [0, null] }
  const send = vi.fn().mockResolvedValueOnce(Response.json(response))
  vi.stubGlobal('fetch', send)
  await expect(rasterValues('index', signal, tile, area)).resolves.toEqual(response)
  for (const invalid of [{ west: 509730 }, { north: 4190240 }, { srid: 4326 }, { values: [0] }, { width: 513 }]) {
    send.mockResolvedValueOnce(Response.json({ ...response, ...invalid }))
    await expect(rasterValues('index', signal, tile, area)).rejects.toThrow('Unexpected response')
  }
})

it('validates the shape and extent of a non-square 30 m overview', async () => {
  const scene = { width: 7751, height: 7871, srid: 32635, west: 352485, east: 585015, north: 4423815, south: 4187685 }
  const body = { ...scene, band: 'NDVI', width: 504, height: 512, values: Array(504 * 512).fill(null) }
  const send = vi.fn().mockResolvedValueOnce(Response.json(body))
  vi.stubGlobal('fetch', send)
  expect((await rasterValues('index', signal, scene)).width).toBe(504)
  send.mockResolvedValueOnce(Response.json({ ...body, east: scene.west + 10 * scene.width }))
  await expect(rasterValues('index', signal, scene)).rejects.toThrow('Unexpected response')
})

const small = { ...tile, width: 2, height: 1, west: 468300, east: 468320, north: 4241430, south: 4241420,
  bandNames: ['NDVI'] }
const pair = { ...small, band: 'NDVI', values: [.25, null] }
it.each([
  { band: 'NDWI' }, { band: '' }, { width: 1, east: 468310, values: [.1] },
  { height: 2, south: 4241410, values: [.1, null, 0, .3] }, { srid: 32636 },
  { west: 468310, east: 468330 }, { north: 4241440, south: 4241430 },
  { srid: 4326, west: 26, east: 27, north: 39, south: 38, width: 1, height: 1, values: [.25], band: 'NDWI' },
])('rejects a valid but unrelated small raster %j', async change => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...pair, ...change })))
  await expect(rasterValues('index', signal, small)).rejects.toThrow('Unexpected response')
})

it('accepts a single cell including a valid zero, but rejects mismatched window bands', async () => {
  const one = { ...small, width: 1, east: 468310 }
  const send = vi.fn().mockResolvedValueOnce(Response.json({ ...one, band: 'NDVI', values: [0] }))
    .mockResolvedValueOnce(Response.json({ ...pair, band: 'NDWI' }))
    .mockResolvedValueOnce(Response.json(pair))
  vi.stubGlobal('fetch', send)
  expect((await rasterValues('index', signal, one)).values).toEqual([0])
  const window = { column: 0, row: 0, width: 2, height: 1 }
  await expect(rasterValues('index', signal, small, window)).rejects.toThrow('Unexpected response')
  await expect(rasterValues('index', signal, small, window)).resolves.toEqual(pair)
})

it('keeps the original band on a reduced overview and verifies WGS 84 bounds without assuming square cells', async () => {
  const overview = { ...tile, band: 'NDWI', width: 512, height: 512, values: Array(512 * 512).fill(null) }
  const geo = { ...small, srid: 4326, west: 26, east: 27, south: 38, north: 39 }
  const send = vi.fn().mockResolvedValueOnce(Response.json(overview))
    .mockResolvedValueOnce(Response.json({ ...pair, ...geo }))
    .mockResolvedValueOnce(Response.json({ ...pair, ...geo, north: 38.99 }))
  vi.stubGlobal('fetch', send)
  await expect(rasterValues('index', signal, { ...tile, bandNames: ['NDVI'] })).rejects.toThrow('Unexpected response')
  await expect(rasterValues('index', signal, geo)).resolves.toEqual({ ...pair, ...geo })
  await expect(rasterValues('index', signal, geo)).rejects.toThrow('Unexpected response')
})
