import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { setTimeout as wait } from 'node:timers/promises'

const origin = process.env.IYTE_API_ORIGIN ?? 'http://127.0.0.1:8080'
assert.match(origin, /^http:\/\/(127\.0\.0\.1|localhost):\d+$/, 'Use a local API origin')
async function request(path, payload) {
  const options = payload === undefined ? {} : {
    method: 'POST',
    ...(payload instanceof FormData
      ? { body: payload }
      : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) }),
  }
  const response = await fetch(origin + '/api' + path, {
    ...options, redirect: 'error', signal: AbortSignal.timeout(30000),
  })
  if (!response.ok) throw new Error(path + ' returned ' + response.status + ' ' + await response.text())
  return response.json()
}

async function createRun() {
  const bytes = await readFile(new URL('../backend/src/test/resources/fixtures/green-red-nir.tif', import.meta.url))
  const data = new FormData()
  data.set('file', new Blob([bytes], { type: 'image/tiff' }), 'green-red-nir.tif')
  const upload = await request('/uploads', data)
  const { item } = await request('/library', { uploadId: upload.artifactId })
  assert.equal(item.inspectionState, 'READY')
  const { project } = await request('/projects', {
    displayName: 'Vegetation demo ' + new Date().toISOString().slice(0, 19),
    itemId: item.itemId, clientRequestId: crypto.randomUUID(),
    workflowMode: 'BASIC', selections: [{ pluginId: 'band-math', operationId: 'NDVI' }],
  })
  const base = '/projects/' + project.projectId
  const { draftVersion } = await request(base + '/draft')
  const { jobId } = await request(base + '/runs', { requestId: crypto.randomUUID(), draftVersion })
  console.log('Project', project.projectId)
  console.log('Job', jobId)
  return jobId
}

const id = process.argv[2] ?? await createRun()
assert.match(id, /^[a-zA-Z0-9_-]+$/)
let job
for (let i = 0; i < 120; i++) {
  job = await request('/jobs/' + id)
  if (['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(job.state)) break
  await wait(500)
}
assert.equal(job.state, 'SUCCEEDED')
const pixel = await request('/artifacts/' + job.results.ndvi.artifactId + '/pixel?longitude=26.625&latitude=38.32')
assert.deepEqual([pixel.column, pixel.row, pixel.band], [2, 1, 'NDVI'])
assert.ok(Math.abs(pixel.value - (3006 - 2006) / (3006 + 2006)) < 1e-6)
console.log('NDVI at column 2, row 1:', pixel.value.toFixed(6))
console.log('Verify this saved result again with: node scripts/demo.mjs ' + id)
