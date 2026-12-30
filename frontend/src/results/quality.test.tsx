import { renderToStaticMarkup } from 'react-dom/server'
import { it, expect } from 'vitest'
import { validQuality, qualityUrl } from '../api/quality'
import { QualityPanel } from './Quality'

const summary = { selected: 800, valid: 600, outside: 400, counts: [600,200,400],
  legend: ['Clear','Cloud','Outside'].map(label => ({ label, color: '#227781' })), rule: 'SCL 20 m' }
const mask = { raw: 'raw', index: 'NDVI', summary }

it('displays quality over selected cells and uses the associated source for the categorical view', () => {
  expect(validQuality(summary, 1200)).toBe(true)
  expect(validQuality({ ...summary, selected: 1200 },1200)).toBe(false)
  expect(validQuality({ ...summary, counts: [600,200,0] },1200)).toBe(false)
  expect(qualityUrl(mask,'preview')).toBe('/api/artifacts/raw/quality/preview?index=NDVI')
  const html = renderToStaticMarkup(<QualityPanel mask={mask} spacing={10} active toggle={() => {}} />)
  expect(html).toContain('75% valid area')
  expect(html).toContain('8 ha selected')
  expect(html).toContain('400 outside')
  expect(html).toContain('Cloud')
  expect(html).not.toContain('histogram')
})

it('describes zero valid cells without an undefined percentage', () => {
  const empty = { ...mask, summary: { ...summary, valid: 0, counts: [0,800,400] } }
  const html = renderToStaticMarkup(<QualityPanel mask={empty} spacing={30} active toggle={() => {}} />)
  expect(html).toContain('0% valid area')
  expect(html).toContain('No valid NDVI')
  expect(html).toContain('72 ha selected')
})

it.each([[1, '&lt;0.01'], [99999, '&gt;99.99'], [100000, '100']])(
  'preserves the difference between exact and rounded extremes for %i valid cells', (valid, label) => {
    const selected = 100000
    const layer = { ...mask, summary: { ...summary, valid, selected, outside: 0, counts: [valid, selected-valid, 0] } }
    const html = renderToStaticMarkup(<QualityPanel mask={layer} spacing={10} active toggle={() => {}} />)
    expect(html).toContain(label + '% valid area')
  },
)
