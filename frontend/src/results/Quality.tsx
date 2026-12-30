import { useCallback } from 'react'
import { qualityPixel, type Mask } from '../api/quality'
import { Resource, useResource } from '../Resource'

const cells = (value: number) => value.toLocaleString('en-US')

export function QualityPanel({ mask, active, toggle, spacing }: {
  mask: Mask, active: boolean, toggle: () => void, spacing: number
}) {
  const { valid, selected, outside, rule, counts, legend } = mask.summary
  const rate = valid / selected * 100
  const percent = valid > 0 && rate < .01 ? '<0.01' : valid < selected && rate > 99.99 ? '>99.99'
    : rate.toLocaleString('en-US', { maximumFractionDigits: 2 })
  return <section className="quality-panel" aria-label={mask.index + ' quality'}>
    <button type="button" aria-pressed={active} onClick={toggle}>
      <i aria-hidden="true" />Quality mask
    </button>
    <strong>{percent}% valid area</strong>
    <span>{cells(valid)} of {cells(selected)} selected cells</span>
    <span>{(selected * spacing ** 2 / 10000).toLocaleString('en-US')} ha selected</span>
    {outside > 0 && <span>{cells(outside)} outside · excluded</span>}
    {valid === 0 && <p role="status">No valid {mask.index} cells in this selection.</p>}
    <p>{rule}</p>
    {active && <ul aria-label="Quality legend">
      {legend.map(({label,color}, i) => counts[i] > 0 && <li key={i}>
        <i style={{ backgroundColor: color }} aria-hidden="true" />
        <span>{label}</span><span className="mono">{cells(counts[i])}</span>
      </li>)}
    </ul>}
  </section>
}

export function QualityReason({ mask, column, row }: { mask: Mask, column: number, row: number }) {
  const read = useCallback((signal: AbortSignal) => qualityPixel(mask, column, row, signal), [mask, column, row])
  const resource = useResource(read)
  return <div className="quality-reason" aria-live="polite">
    <Resource label="pixel quality" {...resource}>{point => {
      const reason = mask.summary.legend[point.code]
      return <>
        <span>{mask.index} quality{point.classification !== null && ' · SCL ' + point.classification}</span>
        {point.qaPixel !== undefined && <span className="mono">QA_PIXEL {point.qaPixel} · QA_RADSAT {point.qaRadsat}</span>}
        <strong><i style={{ backgroundColor: reason.color }} aria-hidden="true" />{reason.label}</strong>
      </>
    }}</Resource>
  </div>
}
