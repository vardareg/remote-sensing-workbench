import assert from 'node:assert/strict'
import { mkdir, readFile } from 'node:fs/promises'
import { chromium } from 'playwright'
import { createServer } from 'vite'
import { audit } from './accessibility.mjs'

const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await mkdir('var/activity', { recursive: true })
  await server.listen()
  const url = server.resolvedUrls.local[0]
  browser = await chromium.launch()
  const page = await browser.newPage({ viewport: { width: 1366, height: 900 } })
  page.setDefaultTimeout(12000)
  const api = page.request
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  const button = name => page.getByRole('button', { name, exact: true })
  const link = name => page.getByRole('link', { name, exact: true })
  const fixtures = '../backend/src/test/resources/fixtures/'
  const base = project => url + 'api/projects/' + project
  const route = project => url + '#/projects/' + project
  async function read(request) {
    const response = await request
    assert(response.ok(), await response.text())
    return response.json()
  }
  async function project(displayName) {
    const upload = await read(api.post(url + 'api/uploads', { multipart: { file: {
      name: 'coast.tif', mimeType: 'image/tiff', buffer: await readFile(fixtures + 'green-red-nir.tif'),
    } } }))
    const { item } = await read(api.post(url + 'api/library', { data: { uploadId: upload.artifactId } }))
    const reply = await read(api.post(url + 'api/projects', { data: {
      displayName, itemId: item.itemId, analyses: ['NDVI'], clientRequestId: crypto.randomUUID(),
    } }))
    return reply.project.projectId
  }
  const a = await project('İzmir coast')
  const b = await project('Urla survey')
  const draft = project => read(api.get(base(project) + '/draft'))
  async function edit(project, providerPreference, change = () => {}) {
    const { draftVersion, schemaVersion, document, layout, inputBindings } = await draft(project)
    change(document)
    return read(api.put(base(project) + '/draft', { data: {
      expectedVersion: draftVersion, schemaVersion, document, layout, inputBindings, providerPreference,
    } }))
  }
  const run = (project, draftVersion) => read(api.post(base(project) + '/runs', { data: {
    draftVersion, requestId: crypto.randomUUID(),
  } }))
  const first = await run(a, 1)
  await page.goto(route(a) + '/activity/' + first.jobId)
  await page.locator('.status-banner progress').waitFor()
  assert.equal(await page.locator('.run-success').count(), 0)
  await button('Changes').click()
  await page.locator('.change-row').first().waitFor()
  assert(await page.locator('.status-banner progress').isVisible())
  assert.equal(await page.locator('.run-row').count(), 0)
  // A failed poll must not override a terminal timeline row after Refresh runs.
  const jobUrl = url + 'api/jobs/' + first.jobId
  await page.route(jobUrl, route => route.abort(), { times: 1 })
  await button('Retry monitoring').waitFor()
  await page.waitForFunction(async path => (await (await fetch(path)).json()).state === 'SUCCEEDED',
    jobUrl, { polling: 300 })
  await button('Runs').click()
  await button('Refresh runs').click()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  await page.locator('.run-row .SUCCEEDED').waitFor()
  assert.equal(await page.locator('.status-banner progress').count(), 0)
  assert.equal(await button('Retry monitoring').count(), 0)
  const updated = await edit(a, 'lightweight-engine')
  const second = await run(a, updated.draftVersion)
  assert.equal(first.revision, second.revision)
  const changed = await edit(a, 'lightweight-engine', document => { document.results[0].name = 'vegetation' })
  const third = await run(a, changed.draftVersion)
  assert.equal(third.revision, 2)
  const before = await draft(a)
  const other = await draft(b)
  assert.notEqual(before.inputBindings[0].artifactId, other.inputBindings[0].artifactId)
  await page.goto(route(b) + '/activity')
  await button('Show draft edits').click()
  await page.locator('.change-row').waitFor()
  assert.equal(await page.locator('.run-row').count(), 0)
  await page.goto(route(b) + '/activity/' + first.jobId)
  await page.getByText(/This run is not available in this project/).waitFor()
  assert.equal(await link('Results').getAttribute('href'), '#/projects/' + b + '/results')
  await page.goto(route(a) + '/activity/' + third.jobId)
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  await button('Runs').click()
  await page.locator('.run-row').nth(2).waitFor()
  assert.equal(await page.locator('.run-row').count(), 3)
  assert.equal(await button('Restore draft').count(), 0)
  await page.locator('.run-row').filter({ hasText: /mock-engine|Mock engine/ }).getByRole('link', { name: 'Open results' }).click()
  await page.locator('.raster-workbench').waitFor()
  assert(page.url().endsWith('/results/' + first.jobId))
  await page.setViewportSize({ width: 320, height: 640 })
  await page.goto(route(a) + '/activity/' + first.jobId)
  const success = page.locator('.run-success')
  await success.waitFor()
  const box = await success.boundingBox()
  assert(box.y >= 0 && box.y + box.height < (await page.locator('.mobile-tabs').boundingBox()).y)
  await page.screenshot({ path: 'var/activity/success.png' })
  await success.getByRole('link', { name: 'Open results' }).press('Enter')
  await page.locator('.raster-workbench').waitFor()
  assert(page.url().endsWith('/results/' + first.jobId))
  await page.setViewportSize({ width: 1366, height: 900 })
  await link('Activity').click()
  await page.locator('.run-row').nth(2).waitFor()
  await audit(page, 'Activity')
  await page.screenshot({ path: 'var/activity/timeline.png', fullPage: true })
  await button('Versions').click()
  await button('Restore draft').nth(1).click()
  for (const width of [1366, 320]) {
    await page.setViewportSize({ width, height: 640 })
    assert(await button('Cancel').evaluate(el => {
      const range = document.createRange()
      range.selectNodeContents(el)
      return range.getClientRects().length === 1 && el.scrollWidth <= el.clientWidth
    }))
  }
  await page.screenshot({ path: 'var/activity/restore-mobile.png' })
  await page.keyboard.press('Escape')
  await page.getByRole('dialog').waitFor({ state: 'hidden' })
  assert.deepEqual(await draft(a), before)
  await button('Restore draft').nth(1).click()
  await button('Cancel').click()
  await page.setViewportSize({ width: 1366, height: 900 })
  assert.deepEqual(await draft(a), before)
  await button('Restore draft').nth(1).click()
  for (const [width,height] of [[1024,768],[1366,768],[1440,900],[1920,1080]]) {
    await page.setViewportSize({width,height})
    assert(await button('Cancel').evaluate(cancel => {
      const dialog = cancel.closest('dialog').getBoundingClientRect()
      const rect = cancel.getBoundingClientRect()
      return rect.left >= dialog.left && rect.right <= dialog.right &&
        cancel.contains(document.elementFromPoint(rect.x + rect.width/2, rect.y + rect.height/2))
    }))
  }
  await page.setViewportSize({ width: 1366, height: 900 })
  await page.screenshot({ path: 'var/activity/restore.png' })
  await button('Restore copy').click()
  await button('Undo').waitFor()
  const restored = await draft(a)
  assert.equal(restored.draftVersion, before.draftVersion + 1)
  assert.equal(restored.baseRevision, 2)
  assert.equal(restored.document.results[0].name, 'ndvi')
  assert.deepEqual(restored.inputBindings, [])
  assert(await button('Run analysis').isDisabled())
  await button('Choose image').waitFor()
  assert.equal(restored.providerPreference, null)
  await button('Undo').click()
  await page.locator('[data-saved=true]').waitFor()
  const undone = await draft(a)
  for (const key of ['document', 'inputBindings', 'providerPreference']) assert.deepEqual(undone[key], before[key])
  assert.deepEqual(await draft(b), other)
  assert.equal((await read(api.get(base(a) + '/activity?kind=runs'))).items.length, 3)
  for (let i = 0; i < 11; i++) await edit(a, i % 2 ? 'lightweight-engine' : 'mock-engine')
  await page.reload()
  await link('Activity').click()
  await button('Changes').click()
  await button('Older activity').click()
  await button('Newer activity').waitFor()
  await page.getByText('Project created', { exact: true }).waitFor()
  const hold = Promise.withResolvers()
  const delivered = Promise.withResolvers()
  const arrived = Promise.withResolvers()
  await page.route('**/activity?kind=runs*', async route => {
    const response = await route.fetch()
    arrived.resolve()
    await hold.promise
    await route.fulfill({ response })
    delivered.resolve()
  }, { times: 1 })
  await button('Runs').click()
  await arrived.promise
  await button('Versions').click()
  await button('Restore draft').nth(1).waitFor()
  hold.resolve()
  await delivered.promise
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  assert.equal(await page.locator('.run-row').count(), 0)
  assert.equal(await button('Restore draft').count(), 2)
  await page.setViewportSize({ width: 390, height: 844 })
  await button('All').click()
  await button('Show draft edits').click()
  await page.locator('.change-row').first().waitFor()
  await button('Runs').click()
  await page.locator('.run-row').nth(2).waitFor()
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390)
  await page.screenshot({ path: 'var/activity/mobile.png', fullPage: true })
  await audit(page, 'Mobile runs')

  const custom = JSON.parse(await readFile(fixtures + 'required-plugins-pipeline.json', 'utf8'))
  custom.stages.find(stage => stage.id === 'pixel').parameters.latitude = 40
  const failing = await edit(b, 'lightweight-engine', document => Object.assign(document, custom))
  const failed = await run(b, failing.draftVersion)
  await page.goto(route(b) + '/activity/' + failed.jobId)
  await page.locator('#jobs strong.FAILED').waitFor()
  assert.equal(await page.locator('.run-success').count(), 0)
  await button('Fix and retry').waitFor()
  assert.equal(await page.locator('.run-row').getByText('Restore draft').count(), 0)
  await button('Fix and retry').click()
  await page.locator('aside[aria-label="Stage settings"]').getByLabel(/latitude/i).fill('38.32')
  await button('Run analysis').click()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  assert.equal((await read(api.get(url + 'api/jobs/' + failed.jobId))).state, 'FAILED')

  // The operation can change while the stage ID and terminal alias stay "ndvi".
  const c = await project('Water survey')
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.goto(route(c) + '/workflow')
  await button('Advanced').click()
  await page.locator('[data-id="ndvi"] .stage-title').click()
  await page.getByRole('combobox', { name: 'Operation', exact: true }).selectOption('NDWI')
  await page.getByLabel('Engine').selectOption('lightweight-engine')
  await button('Run analysis').click()
  await page.locator('.run-success').waitFor()
  const waterRun = page.url()
  await page.locator('.stage-progress li').filter({ hasText: 'NDWI' }).waitFor({ state: 'attached' })
  await page.locator('.run-success a').click()
  await page.locator('select[name=resultLayer]').selectOption({ label: 'NDWI' })
  await edit(c, 'lightweight-engine', document => {
    document.stages.find(s => s.id === 'ndvi').parameters.operation = 'NDVI'
  })
  await page.goto(waterRun)
  await page.reload()
  await page.locator('.stage-progress li').filter({ hasText: 'NDWI' }).waitFor({ state: 'attached' })
  const confirmation = page.waitForEvent('dialog')
  page.once('dialog', dialog => dialog.dismiss())
  await button('Run again').click()
  assert.equal((await confirmation).message().split('\n')[2], 'NDWI')
  assert.deepEqual(errors, [])
  console.log('Activity, pagination, restore, undo, project isolation and fix passed')
} finally {
  await browser?.close()
  await server.close()
}
