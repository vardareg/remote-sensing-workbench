import { afterEach, expect, it, vi } from 'vitest'
import { getImage, listImages, registerImage } from './library'
import { createProject, getProject, renameProject } from './projects'

afterEach(() => vi.unstubAllGlobals())

const id = '00000000-0000-4000-8000-000000000001'
const other = '00000000-0000-4000-8000-000000000002'
const createdAt = '2026-12-25T12:00:00Z'
const item = {
  itemId: id, uploadId: other, displayName: 'coast.tif', createdAt, sizeBytes: 730,
  inspectionState: 'READY', errorCode: null,
}
const image = {
  item, analyses: ['NDVI'], reasons: { NDWI: 'Missing band: green' }, projectCount: 1, duplicateItemId: null,
  raster: { width: 4, height: 3, srid: 4326, west: 26, east: 27, south: 38, north: 39, bandNames: ['red', 'NIR'] },
}
const project = {
  projectId: id, pipelineId: 'p-' + id, displayName: 'Coast', createdAt, updatedAt: createdAt,
  projectVersion: 1, activeJobs: 0, lastSuccessfulJobId: null,
}
const draft = {
  schemaVersion: 1, draftVersion: 1, baseRevision: null, uploadId: other,
  document: { id: project.pipelineId, stages: [], edges: [], inputs: [], results: [] },
}

it('passes filter values, cursor and cancellation to the image list', async () => {
  const fetch = vi.fn().mockResolvedValue(Response.json({ items: [item], nextCursor: null }))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect((await listImages({ q: 'a&b', cursor: 't,1' }, signal)).items).toEqual([item])
  expect(fetch).toHaveBeenCalledWith('/api/library?q=a%26b&cursor=t%2C1', { signal })
})

it('rejects another upload or a ready item without raster metadata', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(image))
    .mockResolvedValueOnce(Response.json({ ...image, raster: null })))
  await expect(registerImage(id)).rejects.toThrow('Unexpected response')
  await expect(getImage(id)).rejects.toThrow('Unexpected response')
})

it('keeps the creation key across retries and rejects a draft from another pipeline', async () => {
  const command = { displayName: 'Coast', itemId: id, analyses: ['NDVI' as const], clientRequestId: other }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json({ project, draft }))
    .mockResolvedValueOnce(Response.json({ project, draft }))
    .mockResolvedValueOnce(Response.json({ project, draft: { ...draft, document: { id: 'other' } } }))
  vi.stubGlobal('fetch', fetch)
  expect(await createProject(command)).toEqual(await createProject(command))
  expect(fetch.mock.calls.map(call => JSON.parse(call[1].body))).toEqual([command, command])
  await expect(getProject(id)).rejects.toThrow('Unexpected response')
})

it('preserves rename conflicts for the caller', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(
    { code: 'PROJECT_CONFLICT', detail: 'Reload before renaming.' }, { status: 409 },
  )))
  await expect(renameProject(id, 'Coast', 1)).rejects.toMatchObject({
    status: 409, body: { code: 'PROJECT_CONFLICT' },
  })
})
