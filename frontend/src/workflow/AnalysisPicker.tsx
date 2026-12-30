import { differenceName } from './dates'
import type { Detail } from '../api/library'
import type { Catalogue } from '../api/platform'
import { ThresholdField } from './ThresholdField'
import { areaKey, operations, reason, sources } from './operations'

const nativePairs: Record<string, [string, string]> = {
  NDVI: ['B08 + B04 · 10 m', 'SR_B5 + SR_B4 · 30 m'],
  NDWI: ['B03 + B08 · 10 m', 'SR_B3 + SR_B5 · 30 m'],
  NDMI: ['B8A + B11 · 20 m', 'SR_B5 + SR_B6 · 30 m'],
  NBR: ['B8A + B12 · 20 m', 'SR_B5 + SR_B7 · 30 m'],
}

export function OperationPicker({ catalogue, image, paired, selected, toggle, inputs, connect, threshold, changeThreshold, disabled }: {
  paired?: boolean, threshold?: number, changeThreshold: (value?: number) => void
  catalogue: Catalogue, image?: Detail, selected: string[], toggle: (key: string) => void,
  inputs: Record<string,string>, connect: (key: string, parent: string) => void, disabled?: boolean
}) {
  const options = operations(catalogue).filter(op => op.basic)
  return <div className="analysis-picker">
    <h2>Analyses</h2>
    {image && options.length > 0 && options.every(op => reason(image,op)) &&
      <p role="alert">No compatible analysis is available for these bands.</p>}
    {options.map(op => {
      const report = op.key === areaKey
      // Geographic fixtures have no native area estimate. Keep incompatible saved settings removable.
      if (report && !image?.product && !selected.includes(op.key)) return null
      const pair = image?.product && op.plugin.id === 'band-math'
        ? nativePairs[op.operationId]?.[image.product.version - 1] : undefined
      const checked = selected.includes(op.key)
      const issue = image ? reason(image, op) : 'Choose an image first.'
      const parents = sources(catalogue, op, selected)
      return <div key={op.key} className="index-option">
        <label className="choice">
          <input type="checkbox" checked={checked} disabled={disabled || !!issue && !checked} onChange={() => toggle(op.key)} />
          <span><strong>{paired && report ? 'Threshold on change' : op.label}</strong>
            {report && !checked && <small>Hectares and % of valid area</small>}
            {!!op.requiredBands.length && <small aria-hidden={!pair}>{pair ?? op.requiredBands.join(' + ')}</small>}{issue && <small className="index-warning">{issue}</small>}</span>
        </label>
        {checked && op.input !== 'PREPARED_RASTER' && <label>Input layer
          <select className="text-field" disabled={disabled} value={inputs[op.key] ?? (parents.length === 1 ? parents[0].key : '')}
            onChange={e => connect(op.key,e.target.value)}>
            <option value="">Choose an input</option>
            {parents.map(p => <option key={p.key} value={p.key}>{paired ? differenceName(p.operationId) : p.label}</option>)}
          </select>
        </label>}
        {checked && report && <>
          {!parents.length && <small className="index-warning">Select an index above to provide the input layer.</small>}
          <ThresholdField value={threshold} disabled={disabled} change={changeThreshold} />
        </>}
      </div>
    })}
    {selected.filter(key => !options.some(op => op.key === key)).map(key =>
      <button key={key} type="button" onClick={() => toggle(key)}>Remove unavailable operation {key}</button>)}
  </div>
}
