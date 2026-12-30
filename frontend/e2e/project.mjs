import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { chromium } from 'playwright'
import { createServer } from 'vite'

const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await server.listen()
  browser = await chromium.launch()
  const url = server.resolvedUrls.local[0]
  const context = await browser.newContext({ viewport: { width: 1366, height: 768 } })
  const api = context.request
  const upload = await api.post(url + 'api/uploads', { multipart: { file: {
    name: 'project.tif', mimeType: 'image/tiff',
    buffer: await readFile('../backend/src/test/resources/fixtures/green-red-nir.tif'),
  } } })
  const image = await api.post(url + 'api/library', { data: { uploadId: (await upload.json()).artifactId } })
  const name = 'Coast ' + Date.now()
  const created = await api.post(url + 'api/projects', { data: {
    displayName: name, itemId: (await image.json()).item.itemId,
    clientRequestId: crypto.randomUUID(), analyses: ['NDVI', 'NDWI'],
  } })
  assert.equal(created.status(), 201)
  const id = (await created.json()).project.projectId
  const base = url + 'api/projects/' + id
  const page = await context.newPage()
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  page.setDefaultTimeout(10000)
  await page.goto(url)
  await page.getByLabel('Search projects').fill(name)
  await page.getByRole('link', { name }).click()
  await page.getByRole('heading', { name }).waitFor()
  const other = await context.newPage()
  await other.goto(page.url())
  await other.getByRole('heading', { name }).waitFor()
  const advanced = { name: 'Advanced', exact: true }
  await page.getByRole('button', advanced).click()
  await other.getByRole('button', advanced).click()
  const run = page.getByRole('button', { name: 'Run analysis' })
  const engine = page.getByLabel('Engine')
  const commits = []
  let accepted
  page.on('request', request => {
    if (request.url() === base + '/runs' && request.method() === 'POST') commits.push(request.postDataJSON())
  })
  // Intercept only the lost response. Leaving routing enabled disables the
  // browser cache and can make the reload outlast the running mock job.
  await page.route(base + '/runs', async route => {
    const response = await route.fetch()
    assert.equal(response.status(), 202)
    accepted = await response.json()
    await route.abort()
  }, { times: 1 })
  await engine.selectOption('lightweight-engine')
  await engine.selectOption('mock-engine')
  await run.click()
  await page.locator('#jobs strong.RUNNING').waitFor()
  // Reload immediately, before the other tab's autosave or a route change
  // consumes the running job's observation window.
  await page.reload()
  await page.locator('#jobs strong.RUNNING').waitFor()
  // Hold the poll we intend to drop until the progress checks are done.
  // A fast completion must not remove the link while Playwright clicks it.
  let dropPoll
  const progressChecked = new Promise(resolve => { dropPoll = resolve })
  await page.route('**/api/jobs/' + accepted.jobId, async route => {
    await progressChecked
    await route.abort()
  }, { times: 1 })
  try {
    await page.getByRole('link', { name: 'Results', exact: true }).click()
    await page.getByRole('progressbar', { name: 'Run progress' }).waitFor()
    assert.equal(await page.locator('.raster-workbench').count(), 0)
    await page.getByRole('link', { name: 'View progress' }).click()
  } finally {
    dropPoll()
  }
  assert.equal(commits.length, 1)
  assert.equal(commits[0].draftVersion, 2)
  const saved = await (await api.get(base + '/draft')).json()
  assert.equal(saved.baseRevision, 1)
  assert.equal(saved.providerPreference, 'mock-engine')
  await page.getByText('Retry monitoring').click()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  await other.getByLabel('Engine').selectOption('lightweight-engine')
  await other.getByText('Download local changes').waitFor()
  assert.equal(await other.getByLabel('Engine').inputValue(), 'lightweight-engine')
  await other.close()
  await page.getByRole('link', { name: 'Workflow', exact: true }).click()
  await page.getByRole('button', advanced).click()
  await engine.selectOption('lightweight-engine')
  await run.click()
  await page.locator('.run-row').getByText(/Lightweight engine/).first().waitFor()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  assert.equal(commits.length, 2)
  assert.equal((await (await api.get(base + '/draft')).json()).baseRevision, 1)
  assert.equal(await page.locator('.run-row .state-pill.SUCCEEDED').count(), 2)
  page.once('dialog', dialog => dialog.accept())
  const replay = page.waitForRequest(base + '/runs')
  await page.locator('.run-row').first().getByRole('button', { name: 'Run again' }).click()
  await replay
  await page.locator('.run-row .state-pill.SUCCEEDED').nth(2).waitFor()
  assert.equal(commits.length, 3)
  assert(commits[2].replayOf)
  // A slow response must not mark a newer edit as saved or start a second writer.
  await page.getByRole('link', { name: 'Workflow', exact: true }).click()
  const versions = []
  let release
  const paused = new Promise(resolve => { release = resolve })
  let arrived
  const writing = new Promise(resolve => { arrived = resolve })
  await page.route(base + '/draft', async route => {
    if (route.request().method() !== 'PUT') return route.continue()
    versions.push(route.request().postDataJSON().expectedVersion)
    const response = await route.fetch()
    if (versions.length === 1) {
      arrived()
      await paused
    }
    await route.fulfill({ response })
  })
  await engine.selectOption('mock-engine')
  await Promise.race([writing, page.waitForTimeout(4000)])
  assert.deepEqual(versions, [3])
  const announcement = page.getByRole('status').filter({ hasText: 'Saving…' })
  const liveRegion = await announcement.elementHandle()
  await engine.selectOption('lightweight-engine')
  await page.waitForTimeout(550)
  assert.deepEqual(versions, [3])
  release()
  await page.getByText('Saved', { exact: true }).waitFor()
  assert(await liveRegion.evaluate(node => node.isConnected && node.textContent === 'Saved'))
  assert.deepEqual(versions, [3, 4])
  const final = await (await api.get(base + '/draft')).json()
  assert.equal(final.providerPreference, 'lightweight-engine')
  assert.equal(final.draftVersion, 5)
  assert.equal(final.baseRevision, 1)
  // A catalogue error pauses writes, but edits must still be protected on reload.
  const refresh = page.getByRole('button', { name: 'Refresh catalogue' })
  const failRefresh = async () => {
    await page.route('**/api/catalogue', route => route.fulfill({
      status: 503, json: { detail: 'Catalogue offline' },
    }), { times: 1 })
    await refresh.click()
    await page.getByText(/Catalogue offline.*Autosave paused/).waitFor()
  }
  const warnsOnUnload = () => page.evaluate(() =>
    !window.dispatchEvent(new Event('beforeunload', { cancelable: true })))
  await page.locator('[data-id="ndvi"] .stage-title').click()
  const label = page.getByLabel('Output label (ndvi)')
  await failRefresh()
  assert(!await warnsOnUnload())
  await label.fill('West fields')
  await page.waitForTimeout(600)
  assert.equal(await page.locator('.save-status').innerText(), 'Unsaved')
  assert(await warnsOnUnload())
  assert.deepEqual(versions, [3, 4])
  await refresh.click()
  await page.locator('.save-status[data-saved=true]').waitFor()
  assert.equal((await (await api.get(base + '/draft')).json()).outputLabels.ndvi, 'West fields')
  assert(!await warnsOnUnload())

  // An older response arriving during a pause must not clear the new edit.
  const resume = Promise.withResolvers()
  await page.route(base + '/draft', async route => {
    const response = await route.fetch()
    await resume.promise
    await route.fulfill({ response })
  }, { times: 1 })
  const inFlight = page.waitForRequest(request => request.url() === base + '/draft' && request.method() === 'PUT')
  await label.fill('Before outage')
  await inFlight
  try {
    await failRefresh()
    await label.fill('After outage')
  } finally {
    resume.resolve()
  }
  await page.getByText('Unsaved', { exact: true }).waitFor()
  assert(await warnsOnUnload())
  assert.equal((await (await api.get(base + '/draft')).json()).outputLabels.ndvi, 'Before outage')
  await refresh.click()
  await page.locator('.save-status[data-saved=true]').waitFor()
  assert.equal((await (await api.get(base + '/draft')).json()).outputLabels.ndvi, 'After outage')
  assert(!await warnsOnUnload())
  await page.getByRole('button', { name: 'Check', exact: true }).click()
  await page.getByText('Workflow connections are valid.').waitFor()
  await page.locator('.stage-title').filter({ hasText: 'ingest' }).first().click()
  await page.getByLabel('External input name').fill('')
  await page.getByText('Saved', { exact: true }).waitFor()
  await page.reload()
  await page.getByRole('heading', { name }).waitFor()
  await page.getByRole('button', { name: 'Advanced', exact: true }).click()
  await page.locator('.stage-title').filter({ hasText: 'ingest' }).first().click()
  assert.equal(await page.getByLabel('External input name').inputValue(), '')
  // Open a running replay in a new tab without any in-memory history.
  const resubmitted = await api.post(base + '/runs', { data: {
    requestId: crypto.randomUUID(), replayOf: accepted.jobId,
  } })
  assert.equal(resubmitted.status(), 202)
  const pending = (await resubmitted.json()).jobId
  const results = await context.newPage()
  results.setDefaultTimeout(10000)
  await results.goto(url + '#/projects/' + id + '/results/' + pending)
  await results.getByText(/Showing saved results/).waitFor()
  await results.locator('image.selectable').waitFor()
  await results.locator('.results-meta').getByText(/project.tif/).waitFor()
  assert.equal(await results.getByRole('link', { name: 'View progress' }).getAttribute('href'),
    '#/projects/' + id + '/activity/' + pending)
  await results.close()
  assert.deepEqual(errors, [])
  console.log('Project autosave, lost response, conflict, recovery and replay passed', id)
} finally {
  await browser?.close()
  await server.close()
}
