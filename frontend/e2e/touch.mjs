import assert from 'node:assert/strict'
import { mkdir, readFile } from 'node:fs/promises'
import { chromium } from 'playwright'
import { createServer } from 'vite'
import { audit } from './accessibility.mjs'

const directory = 'var/touch'
await mkdir(directory, { recursive: true })
const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await server.listen()
  browser = await chromium.launch()
  const page = await browser.newPage({ viewport: { width: 320, height: 640 }, isMobile: true, hasTouch: true })
  page.setDefaultTimeout(15000)
  const url = server.resolvedUrls.local[0]
  await page.goto(url + '#/projects/new')
  const button = name => page.getByRole('button', { name, exact: true })
  await page.getByLabel('Project name').fill('Touch survey')
  await button('Advanced').tap()
  await page.getByRole('button', { name: 'My computer' }).click()
  await page.getByLabel('Local imagery file').setInputFiles('../backend/src/test/resources/fixtures/green-red-nir.tif')
  await button('Upload file').tap()
  await page.locator('.image-info').getByText(/EPSG:4326/).waitFor()
  const back = button('Use this image')
  for (const [width, height] of [[320, 640], [844, 390], [390, 844]]) {
    await page.setViewportSize({ width, height })
    await back.scrollIntoViewIfNeeded()
    const box = await back.boundingBox()
    assert(box && box.y >= 0 && box.y + box.height <= height)
    assert(await back.evaluate(el => {
      const { x, bottom } = el.getBoundingClientRect()
      return document.elementFromPoint(x + 12, bottom - 3) === el
    }))
    await page.screenshot({ path: `${directory}/upload-${width}.png` })
  }
  await audit(page, 'project image review')
  await back.tap()
  await button('Create & open editor').tap()
  await page.locator('.stage').nth(1).waitFor()
  assert.equal(await page.locator('.stage').count(), 2)
  await button('Steps (2)').tap()
  await page.locator('#steps-drawer').getByRole('button', { name: /^Prepare raster/ }).tap()
  const source = page.getByLabel('Source for sourceRaster')
  assert.equal(await source.inputValue(), '["ingest","sourceRaster"]')
  await source.selectOption('')
  await page.locator('.canvas').scrollIntoViewIfNeeded()

  async function add(name) {
    await button('Add stage').tap()
    await page.locator('#stages').getByRole('button', { name, exact: true }).tap()
    await page.locator('aside h3').filter({ hasText: name }).waitFor()
    await page.waitForFunction(() => {
      const canvas = document.querySelector('.canvas').getBoundingClientRect()
      return [...document.querySelectorAll('.stage')].every(stage => {
        const rect = stage.getBoundingClientRect()
        return rect.width > 0 && rect.left >= canvas.left && rect.right <= canvas.right
      })
    })
  }

  const port = (stage, side) => page.locator('.stage').nth(stage).locator('.react-flow__handle-' + side)
  await page.locator('.canvas').evaluate(el => el.scrollIntoView({ block: 'center' }))
  await port(0, 'right').tap()
  await port(1, 'left').tap()
  assert.equal(await page.getByLabel('Source for sourceRaster').inputValue(), '["ingest","sourceRaster"]')

  await add('Band math')
  await page.locator('.canvas').evaluate(el => el.scrollIntoView({ block: 'center' }))
  const session = await page.context().newCDPSession(page)
  const from = await port(1, 'right').boundingBox()
  const to = await port(2, 'left').boundingBox()
  for (let i = 0; i <= 12; i++) {
    const x = from.x + from.width / 2 + (to.x - from.x) * i / 12
    const y = from.y + from.height / 2 + (to.y - from.y) * i / 12
    await session.send('Input.dispatchTouchEvent', {
      type: i === 0 ? 'touchStart' : 'touchMove', touchPoints: [{ x, y }],
    })
  }
  await session.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] })
  assert.equal(await page.getByLabel('Source for raster').inputValue(), '["prepare","preparedRaster"]')
  await page.getByLabel('operation').selectOption('NDVI')
  await page.getByLabel('Terminal result name').fill('ndvi')
  await page.screenshot({ path: `${directory}/connected.png` })
  await page.setViewportSize({ width: 844, height: 390 })
  await page.locator('.save-status[data-saved=true]').waitFor()
  await page.reload()
  await button('Steps (3)').tap()
  await page.locator('#steps-drawer').getByRole('button', { name: /NDVI/ }).tap()
  assert.equal(await page.getByLabel('Source for raster').inputValue(), '["prepare","preparedRaster"]')
  assert.equal(await page.getByLabel('Terminal result name').inputValue(), 'ndvi')
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 844)
  await page.screenshot({ path: directory + '/landscape.png' })
  await page.close()

  const context = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true })
  const api = context.request
  const upload = await api.post(url + 'api/uploads', { multipart: { file: {
    name: 'project.tif', mimeType: 'image/tiff',
    buffer: await readFile('../backend/src/test/resources/fixtures/green-red-nir.tif'),
  } } })
  const image = await api.post(url + 'api/library', { data: { uploadId: (await upload.json()).artifactId } })
  const name = 'İzmir coastal survey'
  const created = await api.post(url + 'api/projects', { data: {
    displayName: name, itemId: (await image.json()).item.itemId,
    clientRequestId: crypto.randomUUID(), analyses: ['NDVI', 'NDWI'],
  } })
  assert.equal(created.status(), 201)
  const id = (await created.json()).project.projectId
  const mobile = await context.newPage()
  await mobile.goto(url + '#/projects/' + id + '/workflow')
  await mobile.getByRole('button', { name: 'Run analysis' }).tap()
  await mobile.locator('#jobs strong.SUCCEEDED').waitFor()
  await mobile.locator('.run-success').getByRole('link', { name: 'Open results' }).tap()
  const map = mobile.locator('image.selectable')
  await map.waitFor()
  await mobile.evaluate(() => window.scrollTo(0, 0))
  const imageBox = await map.boundingBox()
  assert(imageBox.y + imageBox.height <= 844)
  await mobile.screenshot({ path: directory + '/r7-mobile.png', scale: 'css' })
  await mobile.getByRole('button', { name: 'Zoom in' }).tap()
  const svg = mobile.locator('.raster-map')
  await svg.scrollIntoViewIfNeeded()
  const box = await svg.boundingBox()
  const client = await context.newCDPSession(mobile)
  for (let i = 0; i < 6; i++) {
    await client.send('Input.dispatchTouchEvent', {
      type: i ? 'touchMove' : 'touchStart',
      touchPoints: [{ x: box.x + box.width / 2, y: box.y + box.height / 2 + i * 5 }],
    })
  }
  await client.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] })
  assert.equal(await mobile.locator('.profile').count(), 0)
  const moved = await map.boundingBox()
  assert(moved.y + moved.height / 2 > box.y + box.height / 2 + 10)
  await mobile.touchscreen.tap(moved.x + moved.width * 0.625, moved.y + moved.height * 0.5)
  const selection = mobile.locator('[aria-live="polite"] .profile').getByText(/Col 2, Row 1/)
  try {
    await selection.waitFor({ timeout: 10000 })
  } catch (error) {
    await mobile.screenshot({ path: directory + '/selection-failure.png', scale: 'css', fullPage: true })
    throw error
  }
  assert.equal(await mobile.evaluate(() => document.documentElement.scrollWidth), 390)
  await audit(mobile, 'Touch result')
  await mobile.setViewportSize({ width: 844, height: 390 })
  await selection.scrollIntoViewIfNeeded()
  assert(await selection.isVisible())
  assert.equal(await mobile.evaluate(() => document.documentElement.scrollWidth), 844)
  await mobile.getByRole('button', { name: 'Clear selection' }).tap()
  await selection.waitFor({ state: 'detached' })
  assert.equal(await mobile.locator('.profile').count(), 0)
  await context.close()
  console.log('Touch checks passed')
} finally {
  await browser?.close()
  await server.close()
}
