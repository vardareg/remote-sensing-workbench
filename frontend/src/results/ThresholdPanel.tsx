import type { ThresholdReport } from '../api/threshold'
import { cellSize } from '../api/results'

const count = (value: number) => value.toLocaleString('en-US')
const hectares = (value: number) => value.toLocaleString('en-US', {
  minimumFractionDigits: 2, maximumFractionDigits: 2,
}) + ' ha'

function share(percent: number) {
  if (percent > 0 && percent < .01) return '<0.01%'
  if (percent < 100 && percent > 99.99) return '>99.99%'
  return percent.toLocaleString('en-US', { maximumFractionDigits: 2 }) + '%'
}

export function ThresholdPanel({ report, name }: { report: ThresholdReport, name: string }) {
  const { area, selection, grid, index, threshold } = report
  const kind = selection.fullScene ? 'Full scene' : selection.polygon ? 'Polygon' : 'Rectangle'
  return <section className="threshold-report" aria-label={name + ' threshold area'}>
    <h4>{index.replace('delta', 'Δ')} &gt; {threshold}</h4>
    <strong>{hectares(area.aboveHectares)}</strong>
    {area.percentOfValid === null
      ? <p role="status">Percentage undefined. No valid {index} cells in this selection.</p>
      : <span>{share(area.percentOfValid)} of {hectares(area.validHectares)} valid area</span>}
    <span>{count(area.aboveCells)} of {count(area.validCells)} valid cells</span>
    <small>{kind} · {cellSize(grid)} m grid estimate</small>
    <details>
      <summary>Calculation details</summary>
      <dl>
        <dt>Selected</dt><dd>{count(area.selectedCells)}</dd>
        <dt>Invalid</dt><dd>{count(area.invalidCells)}</dd>
        <dt>Outside</dt><dd>{count(area.outsideCells)}</dd>
        <dt>Cell area</dt><dd>{report.cellAreaM2} m²</dd>
      </dl>
      <p>Only valid values strictly above {threshold} count. The threshold alone cannot identify land cover or fire severity.</p>
      <p>EPSG:{grid.srid} · {grid.width} × {grid.height} cells</p>
      <p>Selection in metres<br />E {selection.west} – {selection.east}<br />N {selection.south} – {selection.north}</p>
      {selection.polygon && <p>Vertices · {selection.polygon.replaceAll(',', ' · ')}</p>}
      <p>Report · {name}<br />Source · {report.sourceArtifactId}<br />Run · {report.jobId}</p>
    </details>
  </section>
}
