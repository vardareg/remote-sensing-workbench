import { request } from './platform'

export type QualitySummary = {
  selected: number
  valid: number
  outside: number
  counts: number[]
  legend: { label: string, color: string }[]
  rule: string
}

export function validQuality(summary: QualitySummary, total: number) {
  return !!summary && Number.isSafeInteger(summary.selected) && summary.selected > 0
    && Number.isSafeInteger(summary.outside) && summary.outside >= 0 && summary.selected + summary.outside === total
    && Number.isSafeInteger(summary.valid) && summary.valid >= 0 && summary.valid <= summary.selected
    && Array.isArray(summary.legend) && summary.legend.length > 0 && summary.legend.length <= 256
    && summary.legend.every(entry => entry && typeof entry.label === 'string' && /^#[0-9a-f]{6}$/i.test(entry.color))
    && Array.isArray(summary.counts) && summary.counts.length === summary.legend.length
    && summary.counts.every(count => Number.isSafeInteger(count) && count >= 0)
    && summary.counts.reduce((sum, count) => sum + count, 0) === total && typeof summary.rule === 'string'
}

export type Mask = { raw: string, index: string, summary: QualitySummary }
type Reason = { column: number, row: number, code: number, classification: number | null, qaPixel?: number, qaRadsat?: number }

export function qualityUrl(mask: Mask, endpoint: 'preview' | 'pixel') {
  return '/api/artifacts/' + mask.raw + '/quality/' + endpoint + '?index=' + encodeURIComponent(mask.index)
}

export function qualityPixel(mask: Mask, column: number, row: number, signal: AbortSignal) {
  return request<Reason>(qualityUrl(mask, 'pixel') + '&column=' + column + '&row=' + row, { signal },
    p => p.column === column && p.row === row && Number.isInteger(p.code) && !!mask.summary.legend[p.code]
      && (p.classification === null || Number.isInteger(p.classification))
      && (p.qaPixel === undefined && p.qaRadsat === undefined ||
        [p.qaPixel, p.qaRadsat].every(n => n !== undefined && Number.isInteger(n) && n >= 0 && n <= 65535)))
}
