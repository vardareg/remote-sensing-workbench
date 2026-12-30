import assert from 'node:assert/strict'
import { audit } from './accessibility.mjs'
import { mkdir, readFile } from 'node:fs/promises'
import { chromium } from 'playwright'
import { createServer } from 'vite'

const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await mkdir('var/guided', { recursive: true })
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
  const itemId = (await image.json()).item.itemId
  const page = await context.newPage()
  page.setDefaultTimeout(20000)
  const writes = []
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('request', request => {
    if (request.method() === 'POST') writes.push(request)
  })
  const samples = () => writes.filter(r => r.url().endsWith('/analysis/spectral-profile'))
  const runs = () => writes.filter(r => r.url().endsWith('/runs') || r.url().endsWith('/jobs'))
  const read = async path => {
    const response = await api.get(path)
    assert.equal(response.status(), 200)
    return response.json()
  }
  const card = page.locator('.raster-workbench')
  const map = card.locator('image.selectable')
  const profile = card.locator('.profile')
  async function pick(x, y) {
    const { width, height } = await map.boundingBox()
    await map.click({ position: { x: width * x / 4, y: height * y / 3 } })
  }
  async function check(column, row, values) {
    await profile.getByText(new RegExp(`Col ${column}, Row ${row}`)).waitFor()
    assert.deepEqual(await profile.locator('dd').allTextContents(), values)
  }

  const rgb = await readFile('../backend/src/test/resources/fixtures/green-red-nir.tif')
  const offset = rgb.indexOf('>NIR<')
  assert(offset >= 0)
  rgb.write('BLU', offset + 1)
  const explore = page.getByRole('checkbox', { name: /Explore image/ })
  const button = name => page.getByRole('button', { name, exact: true })

  for (const analyses of [['NDVI'], ['NDWI'], ['NDVI', 'NDWI']]) {
    const created = await api.post(url + 'api/projects', { data: {
      displayName: 'İzmir coastal survey', itemId, analyses, clientRequestId: crypto.randomUUID(),
    } })
    assert.equal(created.status(), 201)
    const id = (await created.json()).project.projectId
    const base = url + 'api/projects/' + id
    if (analyses.length === 2) {
      const { draftVersion, schemaVersion, document, layout, inputBindings, providerPreference } = await read(base + '/draft')
      document.edges = document.edges.filter(edge => edge.target.stageId !== 'ndwi')
      const edit = await api.put(base + '/draft', { data: {
        expectedVersion: draftVersion, schemaVersion, document, layout, inputBindings, providerPreference,
      } })
      assert.equal(edit.status(), 200)
    }
    await page.goto(url + '?project=' + id)
    const run = button('Run analysis')
    const vegetation = page.getByRole('checkbox', { name: /NDVI · Vegetation/ })
    const water = page.getByRole('checkbox', { name: /NDWI · Surface water/ })
    await page.locator('.guided-image-box img').waitFor()
    assert.equal(await explore.count(), 0)
    assert.equal(await vegetation.isChecked(), analyses.includes('NDVI'))
    assert.equal(await water.isChecked(), analyses.includes('NDWI'))
    assert.equal(await page.locator('.react-flow').count(), 0)
    if (analyses.length === 2) {
      assert(await run.isDisabled())
      assert.doesNotMatch(await page.locator('.expected-summary').innerText(), /NDWI/)
      await button('Connect prepared image').click()
      await page.locator('.expected-summary').getByText(/NDWI/).waitFor()
      await page.getByText('Saved', { exact: true }).waitFor()
      const before = await read(base + '/draft')
      await button('Advanced').click()
      await page.locator('.stage').nth(3).waitFor()
      await button('Basic').click()
      await page.locator('.guided-image-box img').waitFor()
      assert.deepEqual(await read(base + '/draft'), before)
      await page.screenshot({ path: 'var/guided/desktop.png' })
      await audit(page, 'Guided')
      await page.setViewportSize({ width: 320, height: 640 })
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 320)
      await page.screenshot({ path: 'var/guided/mobile.png', fullPage: true })
      await audit(page, 'Guided mobile')
      await page.getByText('Preview settings', { exact: true }).click()
      for (const option of [vegetation, water, page.locator('.guided-dock select').first(), run]) {
        await option.focus()
        const rect = await option.boundingBox()
        assert(rect.y >= 0 && rect.y + rect.height < (await page.locator('.mobile-tabs').boundingBox()).y)
      }
      await page.getByText('Preview settings', { exact: true }).click()
      await page.setViewportSize({ width: 1366, height: 768 })
    } else if (analyses.includes('NDVI')) {
      await vegetation.uncheck()
      assert(await run.isDisabled())
      await water.check()
      await vegetation.check()
      await water.uncheck()
      assert(await run.isEnabled())
      await button('Change image').click()
      await page.getByLabel('GeoTIFF file').setInputFiles({ name: 'rgb.tif', mimeType: 'image/tiff', buffer: rgb })
      await button('Upload file').click()
      await button('Use this image').click()
      await page.getByText(/No compatible analysis is available/).waitFor()
      assert.equal(await explore.count(), 0)
      assert(await vegetation.isChecked() && await water.isDisabled() && await run.isDisabled())
      assert.equal(await page.locator('.expected-summary strong').count(), 0)
      await button('Undo').click()
      await page.locator('.expected-summary').getByText(/NDVI/).waitFor()
      assert(await run.isEnabled())
    }
    for (const width of [900, 1024, 1280, 1366]) {
      await page.setViewportSize({ width, height: 768 })
      await page.evaluate(() => window.scrollTo(0, 0))
      const box = await run.boundingBox()
      console.log('Guided', analyses.join(','), width, box.y + box.height)
      assert(box.y >= 0 && box.y + box.height <= 768)
    }
    assert.equal(await page.getByLabel('Engine').count(), 1)
    assert.match(await page.getByLabel('Engine').innerText(), /Mock preparation · Recommended/)
    if (analyses.length === 1 && analyses[0] === 'NDVI') {
      const engine = page.getByLabel('Engine')
      await engine.selectOption('lightweight-engine')
      await page.getByText('Saved', { exact: true }).waitFor()
      assert.equal((await read(base + '/draft')).providerPreference, 'lightweight-engine')
      await button('Advanced').click()
      assert.equal(await engine.inputValue(), 'lightweight-engine')
      await button('Basic').click()
      await engine.selectOption('')
      await page.getByText('Saved', { exact: true }).waitFor()
    }
    const accepted = page.waitForResponse(base + '/runs')
    await run.click()
    const { jobId } = await (await accepted).json()
    await page.locator('#jobs strong.SUCCEEDED').waitFor()
    await page.locator('.run-success').getByRole('link', { name: 'Open results' }).click()
    const path = url + 'api/jobs/' + jobId
    const job = await read(path)
    const graph = await read(url + 'api/pipelines/' + job.pipelineId + '/revisions/' + job.revision)
    assert.doesNotMatch(JSON.stringify([runs().at(-1).postDataJSON(), graph]), /longitude|latitude|spectral-profile|result-join/i)
    assert.deepEqual(Object.keys(job.results).sort(), analyses.map(op => op.toLowerCase()))
    assert.equal(graph.stages.length, analyses.length + 2)
    await map.waitFor()
    assert.equal(samples().length, 0)
    if (analyses.length === 1) continue

    const draft = await read(base + '/draft')
    const prepared = job.stages.find(s => s.stageId === 'prepare').outputs.preparedRaster.artifactId
    const layerPath = url + 'api/artifacts/' + job.results.ndvi.artifactId
    const northwest = await read(layerPath + '/pixel?longitude=26.6&latitude=38.35')
    assert.equal(northwest.column, 0)
    assert.equal(northwest.row, 0)
    assert.equal(northwest.band, 'NDVI')
    assert.equal((await read(layerPath + '/pixel?longitude=26.635&latitude=38.30')).value, null)
    for (const edge of ['longitude=26.64&latitude=38.35', 'longitude=26.6&latitude=38.29']) {
      assert.equal((await api.get(layerPath + '/pixel?' + edge)).status(), 422)
    }
    const distribution = await read(layerPath + '/statistics')
    assert.equal(distribution.valid, 11)
    assert.equal(distribution.missing, 1)
    assert.deepEqual(await read(layerPath + '/statistics'), distribution)
    assert.equal((await api.get(url + 'api/artifacts/' + prepared + '/statistics')).status(), 409)
    await map.hover()
    const box = await map.boundingBox()
    await page.mouse.down()
    await page.mouse.move(box.x + 15, box.y + 15, { steps: 5 })
    await page.mouse.up()
    assert.equal(samples().length, 0)
    await pick(0.5, 0.5)
    await check(0, 0, ['1000', '2000', '3000'])
    await pick(0.7, 0.7)
    await check(0, 0, ['1000', '2000', '3000'])
    await card.locator('.index-readout').nth(1).waitFor()
    await button('Export').click()
    const csv = card.getByRole('button', { name: /CSV/ })
    const download = page.waitForEvent('download')
    await csv.click()
    const file = await download
    assert.equal(file.suggestedFilename(), 'pixel-0-0.csv')
    assert.match(await readFile(await file.path(), 'utf8'), /0,0,"green",1000/)
    const selector = page.locator('select[name=resultLayer]')
    await selector.selectOption(job.results.ndvi.artifactId)
    await button('Compare').click()
    assert.equal(await card.getByLabel('Left layer').locator('option:checked').innerText(), 'Original')
    await card.getByRole('slider', { name: 'Comparison split position' }).press('ArrowRight')
    await pick(0.5, 0.5)
    await check(0, 0, ['1000', '2000', '3000'])
    assert.equal(await card.locator('image').count(), 2)
    // The sampled cell is on the Original side. Selecting NDVI changes the
    // active histogram and export target, without replacing that cell.
    assert.equal(await card.locator('.dock-header h3').innerText(), 'Original')
    await button('NDVI').click()
    await check(0, 0, ['1000', '2000', '3000'])
    await card.getByText('Display settings',{exact:true}).click()
    await card.getByLabel('Opacity').press('ArrowLeft')
    assert.equal(await map.getAttribute('opacity'), '0.99')
    await button('Zoom in').click()
    await button('Fit').click()
    await card.locator('.histogram').waitFor()
    await page.screenshot({ path: 'var/guided/r7-compare.png', fullPage: true })
    await button('Full').click()
    await button('Exit').click()
    await button('Compare').click()
    // Complete a previous layer request after switching the result.
    const releaseLayer = Promise.withResolvers()
    const layerRequest = Promise.withResolvers()
    await page.route('**/api/artifacts/*/pixel?*', async route => {
      const response = await route.fetch()
      layerRequest.resolve()
      await releaseLayer.promise
      await route.fulfill({ response })
    }, { times: 1 })
    await pick(1.5, 1.5)
    await layerRequest.promise
    await selector.selectOption(job.results.ndwi.artifactId)
    await map.waitFor()
    releaseLayer.resolve()
    await check(1, 1, ['1005', '2005', '3005'])
    await map.waitFor()
    await pick(0.4, 0.4)
    await check(0, 0, ['1000', '2000', '3000'])
    assert.equal(samples().length, 2)

    // Hold a real response until after a newer selection has rendered.
    const gate = Promise.withResolvers()
    const delayed = Promise.withResolvers()
    const started = page.waitForRequest('**/api/artifacts/*/profile')
    await page.route('**/api/artifacts/*/profile', async route => {
      try {
        const response = await route.fetch()
        await gate.promise
        await route.fulfill({ response })
        delayed.resolve()
      } catch (error) {
        delayed.reject(error)
      }
    }, { times: 1 })
    await pick(1.5, 0.5)
    await started
    await card.getByLabel('Longitude').fill('26.625')
    await card.getByLabel('Latitude').fill('38.32')
    await card.getByLabel('Latitude').press('Enter')
    await check(2, 1, ['1006', '2006', '3006'])
    await card.locator('.index-readout').nth(1).waitFor()
    await page.screenshot({ path: 'var/guided/r7-inspect.png', fullPage: true })
    await audit(page, 'Inspect result')
    gate.resolve()
    await delayed.promise
    await check(2, 1, ['1006', '2006', '3006'])
    await pick(3.5, 2.5)
    await check(3, 2, ['NoData', 'NoData', 'NoData'])
    assert.equal(samples().length, 5)
    for (const request of samples()) assert.equal(request.postDataJSON().preparedRasterId, prepared)
    assert.deepEqual(await read(path), job)
    assert.deepEqual(await read(base + '/draft'), draft)
    assert.equal(runs().length, 3)
  }

  // New project setup no longer exposes EXPLORE; RGB-only uploads block creation without offering it.
  await page.goto(url + '#/projects/new')
  await page.getByRole('button', { name: 'My computer' }).click()
  await page.getByLabel('Local imagery file').setInputFiles({ name: 'coast-rgb.tif', mimeType: 'image/tiff', buffer: rgb })
  await button('Upload file').click()
  await button('Use this image').click()
  await page.getByText(/No compatible analysis is available/).waitFor()
  assert.equal(await explore.count(), 0)
  assert(await button('Create project').isDisabled())

  // Existing legacy EXPLORE projects remain readable as read-only custom workflows and can still run.
  const rgbUpload = await api.post(url + 'api/uploads', { multipart: { file: {
    name: 'legacy-rgb.tif', mimeType: 'image/tiff', buffer: rgb,
  } } })
  const rgbImage = await api.post(url + 'api/library', { data: { uploadId: (await rgbUpload.json()).artifactId } })
  const legacyCreated = await api.post(url + 'api/projects', { data: {
    displayName: 'Legacy prepared image', itemId: (await rgbImage.json()).item.itemId,
    analyses: ['EXPLORE'], clientRequestId: crypto.randomUUID(),
  } })
  assert.equal(legacyCreated.status(), 201)
  const legacy = (await legacyCreated.json()).project
  await page.goto(url + '#/projects/' + legacy.projectId + '/workflow')
  await page.getByRole('heading', { name: 'Image preparation workflow' }).waitFor()
  assert.equal(await explore.count(), 0)
  await page.screenshot({ path: 'var/guided/legacy-explore.png' })
  await audit(page, 'Legacy explore workflow')
  await button('Open Advanced').click()
  await page.locator('.stage').nth(1).waitFor()
  const started = page.waitForResponse(url + 'api/projects/' + legacy.projectId + '/runs')
  await button('Run analysis').click()
  const { jobId } = await (await started).json()
  await page.locator('#jobs strong.SUCCEEDED').waitFor()
  await page.locator('.run-success').getByRole('link', { name: 'Open results' }).click()
  await map.waitFor()
  const job = await read(url + 'api/jobs/' + jobId)
  assert.equal(job.stages.length, 2)
  const output = job.results['image-preview']
  assert.equal(output.type, 'PREPARED_RASTER')
  await pick(2.5, 1.5)
  await check(2, 1, ['1006', '2006', '3006'])
  assert.deepEqual(await profile.locator('dt').allTextContents(), ['green', 'red', 'BLU'])
  assert.equal(samples().at(-1).postDataJSON().preparedRasterId, output.artifactId)
  assert.equal(runs().length, 4)
  assert.deepEqual(errors, [])
  console.log('Guided index runs, Results pixel inspection, and legacy EXPLORE read-only flow passed')
} finally {
  await browser?.close()
  await server.close()
}
