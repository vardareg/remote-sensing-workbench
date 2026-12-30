import assert from 'node:assert/strict'
import { mkdir, readFile } from 'node:fs/promises'
import { chromium } from 'playwright'
import { createServer } from 'vite'
import { audit } from './accessibility.mjs'

const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await mkdir('var/acceptance', { recursive: true })
  await server.listen()
  const url = server.resolvedUrls.local[0]
  browser = await chromium.launch()
  const page = await browser.newPage({ hasTouch: true })
  page.setDefaultTimeout(15000)
  const api = page.request
  const errors = []
  const requests = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('request', request => requests.push(new URL(request.url()).pathname))
  const button = name => page.getByRole('button', { name, exact: true })
  const post = async (path, options) => {
    const response = await api.post(url + 'api/' + path, options)
    assert(response.ok(), await response.text())
    return response.json()
  }

  const status = await api.get(url + 'api/system/status')
  assert.deepEqual(await status.json(), {
    service: 'iyte-grad-platform', status: 'UP', phase: 'R9_PROJECT_WORKSPACE',
  })

  // Force both lists past their page sizes, even on an empty rehearsal database.
  const buffer = await readFile('../backend/src/test/resources/fixtures/green-red-nir.tif')
  const title = 'İzmir coastal survey with a long project name for mobile keyboard navigation ' + Date.now()
  let project
  for (let i = 0; i < 13; i++) {
    const file = { name: 'coast-' + i + '.tif', mimeType: 'image/tiff', buffer }
    const { artifactId } = await post('uploads', { multipart: { file } })
    const { item } = await post('library', { data: { uploadId: artifactId } })
    const data = { displayName: i >= 11 ? title : 'Survey ' + i, clientRequestId: crypto.randomUUID(),
      itemId: item.itemId, analyses: i === 11 ? ['NDVI', 'NDWI'] : ['NDVI'] }
    project = (await post('projects', { data })).project
  }
  await page.goto(url)
  await button('More projects').waitFor()
  const focused = locator => locator.evaluate(node => node === document.activeElement)
  assert(await focused(page.getByRole('main')))
  for (let i = 0; i < 4; i++) await page.keyboard.press('Tab')
  assert(await focused(page.getByRole('link', { name: 'New project' })))
  await page.keyboard.press('Tab')
  assert(await focused(page.getByRole('searchbox', { name: 'Search projects' })))
  await page.keyboard.press('Shift+Tab')
  await page.keyboard.press('Enter')
  await page.waitForURL('**/#/projects/new')
  await page.goBack()
  await button('More projects').waitFor()
  assert.equal(await page.locator('.project-card').count(), 12)
  const cards = page.locator('.project-card').filter({ hasText: title })
  assert.equal(await cards.count(), 2)
  assert.match(await cards.first().innerText(), /coast-12.tif · NDVI/)
  assert.match(await cards.last().innerText(), /coast-11.tif · NDVI, NDWI/)
  assert(!requests.some(path => path.startsWith('/api/projects/')))
  await page.screenshot({ path: 'var/acceptance/cards.png' })
  await button('More projects').click()
  await button('First page').waitFor()
  await page.goto(url + '#/library')
  await page.locator('.library-stage-frame img').waitFor()
  await button('Upload').click()
  await page.getByText(/Up to 1 MB · North-up WGS 84 GeoTIFF/).waitFor()
  await page.getByLabel('Upload GeoTIFF file').setInputFiles({
    name: 'invalid.tif', mimeType: 'image/tiff', buffer: Buffer.from('broken'),
  })
  await page.getByText(/Unsupported image. Saved in Data Library/).waitFor()
  await button('Next page').waitFor()
  assert.equal(await page.locator('.image-list strong').count(), 10)
  await button('Next page').click()
  await button('Previous').waitFor()
  assert(!requests.some(path => path.startsWith('/api/artifacts/')))
  assert(new Set(requests.filter(path => path.endsWith('/preview'))).size <= 28)

  // An Advanced alias can contradict the actual operation.
  const draftUrl = url + 'api/projects/' + project.projectId + '/draft'
  const { draftVersion, schemaVersion, document, layout, inputBindings, providerPreference } =
    await (await api.get(draftUrl)).json()
  document.results[0].name = 'ndwi'
  const edit = await api.put(draftUrl, { data: {
    expectedVersion: draftVersion, schemaVersion, document, layout, inputBindings, providerPreference,
  } })
  assert(edit.ok())
  await page.goto(url + '#/projects/' + project.projectId + '/workflow')
  await page.locator('.guided-image-box img').waitFor()
  const widths = [[320, 640], [390, 844], [844, 390], [1366, 768], [1440, 900], [3072, 1728]]
  for (const [width, height] of widths) {
    await page.setViewportSize({ width, height })
    const centers = await page.locator('.edit-actions button').evaluateAll(buttons => buttons.map(button => {
      const { top, height } = button.getBoundingClientRect()
      return top + height / 2
    }))
    assert.equal(centers.length, 3)
    assert(Math.max(...centers) - Math.min(...centers) <= 1, JSON.stringify({ width, centers }))
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width)
  }
  await page.setViewportSize({ width: 1366, height: 768 })
  const change = button('Change image')
  await change.focus()
  await page.keyboard.press('Enter')
  await page.getByRole('dialog').waitFor()
  await page.keyboard.press('Escape')
  await page.getByRole('dialog').waitFor({ state: 'hidden' })
  assert(await change.evaluate(node => node === document.activeElement))
  await button('Run analysis').focus()
  const ticket = page.waitForResponse('**/runs')
  await page.keyboard.press('Enter')
  const { jobId } = await (await ticket).json()
  const polls = () => requests.filter(path => path === '/api/jobs/' + jobId).length
  await page.locator('#jobs strong.RUNNING').waitFor()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  const terminal = polls()
  assert(terminal > 1 && terminal <= 8, 'Single poll loop expected for 5s engine delay: ' + terminal)
  await new Promise(resolve => setTimeout(resolve, 1200))
  assert.equal(polls(), terminal)
  await page.locator('.run-success').getByRole('link', { name: 'Open results' }).press('Enter')
  const job = await (await api.get(url + 'api/jobs/' + jobId)).json()
  const layerSelect = page.locator('select[name=resultLayer]')
  const original = await layerSelect.inputValue()
  const layerDetails = page.locator('.raster-dock .layer-details')
  for (const id of await layerSelect.locator('option').evaluateAll(options => options.map(option => option.value))) {
    await layerSelect.selectOption(id)
    if (!await layerDetails.evaluate(node => node.open)) await layerDetails.locator('summary').click()
    const producer = job.stages.find(stage => Object.values(stage.outputs).some(output => output.artifactId === id))
    const port = Object.keys(producer.outputs).find(key => producer.outputs[key].artifactId === id)
    assert.equal(await layerDetails.locator('code').textContent(), id)
    assert((await layerDetails.locator('dd').allTextContents()).includes(producer.stageId))
    assert((await layerDetails.locator('dd').allTextContents()).includes(port))
  }
  await layerSelect.selectOption(original)
  if (await layerDetails.evaluate(node => node.open)) await layerDetails.locator('summary').click()
  const map = page.locator('.raster-map image')
  await map.waitFor()
  assert.equal(await page.locator('.dock-header h3').textContent(), 'Original')
  assert.equal(await page.locator('select[name=resultLayer] option:checked').innerText(), 'Original')
  for (const [width, height] of widths) {
    await page.setViewportSize({ width, height })
    await page.evaluate(() => scrollTo(0, 0))
    const before = await map.boundingBox()
    if (width === 320) await page.screenshot({ path: 'var/acceptance/mobile.png' })
    if (width === 844) await page.screenshot({ path: 'var/acceptance/landscape.png' })
    assert(before.y + before.height <= height, JSON.stringify({ width, height, before }))
    await map.hover()
    assert.equal(await map.count(), 1)
    assert.equal((await map.boundingBox()).width, before.width)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width)
    if (width === 3072) await page.screenshot({ path: 'var/acceptance/wide.png' })
  }
  for (const [width, height] of widths.slice(0, 2)) {
    await page.setViewportSize({ width, height })
    const menu = (await page.locator('.mobile-tabs').boundingBox()).y
    const details = page.locator('.layer-details summary')
    if (!await details.isVisible()) await button('Inspector').click()
    const targets = [button('Export'), details]
    await page.evaluate(() => scrollTo(0, 0))
    await button('Full').focus()
    for (const key of ['Tab', 'Shift+Tab']) {
      if (key === 'Shift+Tab') await page.keyboard.press('Tab')
      for (const target of key === 'Tab' ? targets : targets.toReversed()) {
        for (let step = 0; step < 16; step++) {
          await page.keyboard.press(key)
          if (await focused(target)) break
        }
        assert(await focused(target))
        const rect = await target.boundingBox()
        console.log(width, key, await target.innerText(), rect.y, rect.y + rect.height, menu)
        assert(rect.y >= 5 && rect.y + rect.height + 5 <= menu)
        if (key === 'Tab') await page.screenshot({ path: 'var/acceptance/focus-' + width + '-' + (target === details ? 'details' : 'export') + '.png' })
      }
    }
    await details.tap()
    await page.locator('.layer-details[open]').waitFor()
    await details.tap()
    await button('Export').tap()
    await page.getByRole('group', { name: 'Export options' }).waitFor()
    await page.keyboard.press('Escape')
  }
  await page.setViewportSize({ width: 1366, height: 768 })
  const broken = await browser.newPage()
  broken.on('pageerror', error => errors.push(error.message))
  await broken.route('**/api/artifacts/*/values', route => route.fulfill({ status: 503 }))
  await broken.route('**/api/artifacts/*/preview*', route => route.fulfill({
    headers: { 'x-fixture': 'broken' }, contentType: 'image/png', body: 'invalid',
  }))
  const failure = broken.waitForResponse('**/api/artifacts/*/preview*')
  await broken.goto(page.url())
  assert.equal((await failure).headers()['x-fixture'], 'broken')
  await broken.getByText('Preview could not be loaded.').waitFor({ timeout: 5000 })
  assert.equal(await broken.locator('.raster-map image').count(), 0)
  await audit(broken, 'Broken preview')
  assert.equal(await broken.getByText(/Showing grayscale preview/).count(), 0)
  await broken.unroute('**/api/artifacts/*/preview*')
  await broken.getByRole('button', { name: 'Retry preview' }).click()
  await broken.locator('.raster-map image').first().waitFor()
  await broken.getByText(/Showing grayscale preview/).waitFor({ timeout: 5000 })
  await broken.unroute('**/api/artifacts/*/values')
  assert.equal(await broken.getByText('Preview could not be loaded.').count(), 0)
  // Validate an unavailable plugin, then simulate opening that draft without writing it.
  const saved = await (await api.get(draftUrl)).json()
  const unavailable = structuredClone(saved)
  const ingest = unavailable.document.stages.find(stage => stage.id === 'ingest')
  ingest.reference.id.value = 'uninstalled-ingestor'
  const report = await post('pipelines/validate', { data: unavailable.document })
  assert(!report.valid && report.issues.some(issue => issue.code === 'MISSING_PLUGIN'))
  await page.route(draftUrl, route => route.fulfill({ json: unavailable }))
  await page.goto(url)
  await page.locator('.project-grid').waitFor()
  await page.goto(url + '#/projects/' + project.projectId + '/workflow')
  await page.getByText('Unavailable stage contract for ingest.').waitFor()
  const tab = name => page.getByRole('link', { name, exact: true })
  await tab('Activity').click()
  await page.locator('.run-row').getByRole('link', { name: 'Open results' }).click()
  await map.waitFor()
  assert(page.url().endsWith('/results/' + jobId))
  await page.reload()
  await map.waitFor()
  await tab('Workflow').click()
  await page.getByText('Unavailable stage contract for ingest.').waitFor()
  await page.unroute(draftUrl)
  await button('Retry project').press('Enter')
  await page.locator('.guided-image-box img').waitFor()
  assert.deepEqual(await (await api.get(draftUrl)).json(), saved)
  const updated = structuredClone(saved.document)
  updated.stages.find(stage => stage.id === 'ndvi').parameters.operation = 'NDWI'
  const changeDraft = await api.put(draftUrl, { data: {
    document: updated, expectedVersion: saved.draftVersion, schemaVersion: saved.schemaVersion,
    layout: saved.layout, inputBindings: saved.inputBindings, providerPreference: saved.providerPreference,
  } })
  assert(changeDraft.ok(), await changeDraft.text())
  await page.goto(url + '#/projects')
  const card = page.locator('.project-card').filter({ hasText: 'coast-12.tif' }).filter({ hasText: title })
  await card.getByText(/coast-12.tif · NDWI/).waitFor()
  await card.getByRole('link', { name: 'Results' }).click()
  await map.waitFor()
  assert(page.url().endsWith('/results/' + jobId))
  assert.equal(await page.locator('.dock-header h3').textContent(), 'Original')
  // The stored alias is ndwi, but this historical run produced NDVI.
  await page.locator('select[name=resultLayer]').selectOption({label:'NDVI'})
  assert.equal(await page.locator('.dock-header h3').textContent(), 'NDVI')
  await page.locator('.stage-badge').filter({hasText:'NDVI'}).waitFor()
  await page.locator('.hist-bar').first().focus()
  const endpoints = await page.locator('.hist-axis > span').allTextContents()
  assert.equal(endpoints.length, 2)
  assert.notEqual(endpoints[0], endpoints[1])
  await page.screenshot({ path: 'var/acceptance/ndvi.png', fullPage: true })
  assert.deepEqual(errors, [])
  console.log(JSON.stringify({ chromium: browser.version(), widths, terminal, projects: 13, files: 14 }))
} finally {
  await browser?.close()
  await server.close()
}
