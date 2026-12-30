import { afterEach, expect, it, vi } from 'vitest'
import { getCatalogue, uploadFile } from './platform'

afterEach(() => vi.unstubAllGlobals())

it('requests the catalogue through the proxy and forwards cancellation', async () => {
  const fetch = vi.fn().mockResolvedValue(Response.json({ plugins: [], capabilities: [], compatibility: [], providers: [] }))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect(await getCatalogue(signal)).toEqual({ plugins: [], capabilities: [], compatibility: [], providers: [] })
  expect(fetch).toHaveBeenCalledWith('/api/catalogue', { signal })
})

it('sends a multipart file and returns the upload for library registration', async () => {
  const upload = { artifactId: 'source-1', type: 'UPLOADED_GEOTIFF' }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(upload, { status: 201 }))
  vi.stubGlobal('fetch', fetch)
  const file = new File(['abc'], 'source.tif')
  const result = await uploadFile(file)
  expect(fetch).toHaveBeenCalledWith('/api/uploads', { method: 'POST', body: expect.any(FormData) })
  expect(fetch.mock.calls[0][1].body.get('file')).toBe(file)
  expect(result).toEqual(upload)
})

it.each([
  [{ title: 'Conflict', detail: 'MISSING_PAYLOAD' }, 'MISSING_PAYLOAD'],
  [{ error: 'Bad Request', message: 'Empty upload' }, 'Empty upload'],
  [{ error: 'Bad Request' }, 'Bad Request'],
])('preserves structured server errors from %j', async (body, expected) => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body, { status: 400 })))
  await expect(getCatalogue()).rejects.toThrow('HTTP 400 · ' + expected)
})

it('handles non-JSON proxy errors', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('Unavailable', { status: 502 })))
  await expect(getCatalogue()).rejects.toThrow('HTTP 502')
})

it('reports network failures', async () => {
  vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('fetch failed')))
  await expect(getCatalogue()).rejects.toThrow('Cannot reach the server')
})

it('rejects malformed successful responses', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ plugins: [null] })))
  await expect(getCatalogue()).rejects.toThrow('Unexpected response')
})

it('rejects unusable capability ports before rendering the editor', async () => {
  const capability = {
    id: 'raster.prepare', category: 'PROCESSING_ENGINE', parameterSchema: {},
    ports: [{ name: 'sourceRaster', type: 'SOURCE_RASTER', required: true }],
  }
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ plugins: [], capabilities: [capability], compatibility: [], providers: [] })))
  await expect(getCatalogue()).rejects.toThrow('Unexpected response')
})
