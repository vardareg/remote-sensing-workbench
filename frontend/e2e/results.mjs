import assert from 'node:assert/strict'
import { chromium } from 'playwright'
import { createServer } from 'vite'

const server = await createServer({ server: { host: '127.0.0.1', port: 0 } })
let browser
try {
  await server.listen()
  browser = await chromium.launch()
  const page = await browser.newPage()
  page.setDefaultTimeout(5000)
  let stats = { band: 'NDVI', valid: 2, missing: 0, min: -0.1, mean: 0.4, max: 0.9, histogram: [1, 1] }
  await page.route('**/api/artifacts/index/statistics', route => route.fulfill({
    json: stats,
  }))
  await page.route('**/*.png*', route => route.fulfill({
    contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="2" height="1"/>',
  }))

  for (const query of ['', '?project=demo']) {
    await page.goto(server.resolvedUrls.local[0] + 'e2e/results.html' + query)
    await page.getByRole('tab', { name: 'Layers' }).click()
    await page.getByLabel('Compare with').selectOption('/original.png')
    const primary = page.locator('image[href^="/prepared.png"]')
    const comparison = page.locator('image[href^="/original.png"]')
    const originalUrl = await primary.getAttribute('href')
    const red = page.locator('select[name="channel-r"]')
    await red.nth(1).selectOption('NIR')
    assert.match(await comparison.getAttribute('href'), /r=NIR/)
    assert.equal(await primary.getAttribute('href'), originalUrl)
    await page.getByRole('button', { name: 'Export' }).click()
    assert.equal(await page.getByText('Layer preview (PNG)').getAttribute('href'), originalUrl)
    await red.first().selectOption('green')
    assert.match(await primary.getAttribute('href'), /r=green/)
    assert.match(await comparison.getAttribute('href'), /r=NIR/)
  }

  const axis = await page.locator('.hist-axis').boundingBox()
  const tick = await page.locator('.hist-zero').boundingBox()
  assert.ok(Math.abs(tick.x + tick.width / 2 - axis.x - axis.width * 0.1) < 1)

  stats = { ...stats, min: 0.1992, mean: 0.2, max: 0.2008 }
  await page.reload()
  await page.getByRole('tab', { name: 'Layers' }).click()
  const bars = page.locator('.hist-bar')
  await bars.first().focus()
  await page.getByText('0.1992 to 0.2: 1 cell').waitFor()
  await bars.last().hover()
  await page.getByText('0.2 to 0.2008: 1 cell').waitFor()

  stats = { ...stats, min: 0.2, max: 0.2, histogram: [2] }
  await page.reload()
  await page.getByRole('tab', { name: 'Layers' }).click()
  await bars.first().focus()
  await page.getByText('0.2: 2 cells').waitFor()
  stats = { ...stats, min: null, mean: null, max: null, histogram: [], valid: 0, missing: 2 }
  await page.reload()
  await page.getByRole('tab', { name: 'Layers' }).click()
  await page.getByText('0 valid, 2 NoData').waitFor()
  assert.equal(await bars.count(), 0)

  const pixels = await page.evaluate(async () => {
    const { renderGridDataUrl } = await import('/src/results/lut.ts')
    const image = new Image()
    image.src = renderGridDataUrl({ width: 2, height: 1, band: 'NDVI', values: [0, null] }, 'lut', 'auto')
    await image.decode()
    const ctx = document.createElement('canvas').getContext('2d')
    ctx.drawImage(image, 0, 0)
    return [...ctx.getImageData(0, 0, 2, 1).data]
  })
  assert.deepEqual(pixels, [227, 229, 222, 255, 0, 0, 0, 0])
} finally {
  await browser?.close()
  await server.close()
}
