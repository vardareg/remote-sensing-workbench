import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { setTimeout as delay } from 'node:timers/promises'
import { chromium } from 'playwright'
import { preview } from 'vite'
import { audit } from './accessibility.mjs'

const origin = process.env.IYTE_API_ORIGIN
assert.match(origin ?? '', /^http:\/\/127\.0\.0\.1:\d+$/, 'Use a disposable loopback API')
const server = await preview({ preview: { host: '127.0.0.1', port: 0, proxy: { '/api': origin } } })
const browser = await chromium.launch()
try {
  const page = await browser.newPage({ viewport: { width: 1366, height: 768 }, locale: 'en-US' })
  page.setDefaultTimeout(12000)
  const api = page.request
  const go = route => page.goto(server.resolvedUrls.local[0] + '#/' + route)
  const name = 'Twin ' + crypto.randomUUID().slice(0, 8)
  const buffer = await readFile('../backend/src/test/resources/fixtures/green-red-nir.tif')
  async function create(path, options) {
    const response = await api.post(origin + '/api/' + path, options)
    assert.equal(response.status(), 201, await response.text())
    return response.json()
  }
  async function twin() {
    const { artifactId } = await create('uploads', { multipart: {
      file: { name: name + '.tif', mimeType: 'image/tiff', buffer },
    } })
    const { item } = await create('library', { data: { uploadId: artifactId } })
    const { project } = await create('projects', { data: { displayName: name, itemId: item.itemId,
      clientRequestId: crypto.randomUUID(), analyses: ['NDVI'] } })
    return { project, item }
  }
  const keep = await twin()
  const target = await twin()
  assert.equal(keep.item.displayName, target.item.displayName)
  const upload = '/api/library/' + target.item.itemId
  const project = '/api/projects/' + target.project.projectId
  const submission = await api.post(origin + project + '/runs', {
    data: { requestId: crypto.randomUUID(), draftVersion: 1 },
  })
  assert.equal(submission.status(), 202)
  const { jobId } = await submission.json()
  const deadline = Date.now() + 45000
  let state
  do {
    await delay(150)
    state = (await (await api.get(origin + '/api/jobs/' + jobId)).json()).state
  } while (['RUNNING', 'QUEUED'].includes(state) && Date.now() < deadline)
  assert.equal(state, 'SUCCEEDED')
  const restored = await api.post(origin + project + '/draft/restore', {
    data: { revision: 1, expectedVersion: 1 },
  })
  assert.equal(restored.status(), 200)
  assert.deepEqual((await restored.json()).inputBindings, [])
  assert.equal((await (await api.get(origin + upload)).json()).projectCount, 0)
  const deletes = []
  page.on('request', request => {
    if (request.method() === 'DELETE') deletes.push(new URL(request.url()).pathname)
  })
  const button = (root, label) => root.getByRole('button', { name: label, exact: true })
  const card = twin => page.locator('article').filter({ has: page.locator('a[href*="' + twin.project.projectId + '"]') })
  const removeUpload = button(page, 'Delete upload')
  const removeProject = button(card(target), 'Delete project')
  async function confirm(control, path, status) {
    const before = deletes.length
    const response = status && page.waitForResponse(r => new URL(r.url()).pathname === path
      && r.request().method() === 'DELETE')
    const prompt = page.waitForEvent('dialog')
    const click = control.press('Enter')
    const dialog = await prompt
    assert.equal(dialog.type(), 'confirm')
    assert(dialog.message().includes(name))
    if (status) await dialog.accept()
    else await dialog.dismiss()
    await click
    if (response) assert.equal((await response).status(), status)
    assert.deepEqual(deletes.slice(before), status ? [path] : [])
    assert.equal((await api.get(origin + path)).status(), status === 200 ? 404 : 200)
  }

  // Simulate a pending inspection deterministically, without a multi-GB upload.
  const pending = crypto.randomUUID()
  await page.route('**/api/library/' + pending, route => route.fulfill({ json: {
    item: { ...keep.item, itemId: pending, kind: 'UPLOADED_PRODUCT', inspectionState: 'PENDING' },
    product: null, raster: null, coverage: null, archiveSha256: 'a'.repeat(64),
    reasons: {}, analyses: [], projectCount: 0, duplicateItemId: null,
  } }))
  await go('library?item=' + pending)
  assert(await removeUpload.isDisabled())
  await go('projects')
  await card(target).waitFor()
  await go('library?item=' + target.item.itemId)
  await page.getByText('Current drafts', { exact: true }).waitFor()
  assert.equal(await page.locator('dt:has-text("Current drafts") + dd').innerText(), '0')
  await page.getByText(/past runs can also prevent deletion/).waitFor()
  await confirm(removeUpload, upload)
  await confirm(removeUpload, upload, 409)
  await page.getByText(/used by project/i).first().waitFor()
  assert.equal(new URL(page.url()).hash, '#/library?item=' + target.item.itemId)
  await audit(page, 'Referenced upload')
  // Keep a running card next to the identically named, deletable one.
  await page.route('**/api/projects?*', async route => {
    const response = await route.fetch()
    const json = await response.json()
    const active = json.items.find(p => p.projectId === keep.project.projectId)
    if (active) active.activeJobs = 1
    await route.fulfill({ response, json })
  })
  await go('projects')
  await page.getByLabel('Search projects').fill(name)
  await card(keep).getByText('1 running').waitFor()
  assert(await button(card(keep), 'Delete project').isDisabled())
  await confirm(removeProject, project)
  await confirm(removeProject, project, 200)
  await card(target).waitFor({ state: 'detached' })
  await card(keep).waitFor()
  assert.equal(new URL(page.url()).hash, '#/projects')
  await go('library?item=' + target.item.itemId)
  await confirm(removeUpload, upload, 200)
  await page.waitForURL(url => !url.hash.includes(target.item.itemId))
  await page.waitForLoadState('networkidle')
  assert(!page.url().includes(target.item.itemId))
  assert.equal((await api.get(origin + '/api/projects/' + keep.project.projectId)).status(), 200)
  assert.equal((await api.get(origin + '/api/library/' + keep.item.itemId)).status(), 200)
  assert.deepEqual(deletes, [upload, project, upload])
  console.log('Deletion checks passed', deletes)
} finally {
  await browser.close()
  await server.close()
}
