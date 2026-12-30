import { useId } from 'react'

export function ThresholdField({ value, change, disabled, errorId }: {
  value?: number, change: (value?: number) => void, disabled?: boolean, errorId?: string
}) {
  const hint = useId()
  return <div className="threshold-field">
    <label>Threshold
      <input className="text-field" name="threshold" type="number" step="any" required disabled={disabled}
        placeholder="e.g. 0.30" aria-describedby={[hint, errorId].filter(Boolean).join(' ')}
        aria-invalid={!!errorId} value={value ?? ''}
        onChange={event => {
          const number = event.target.valueAsNumber
          change(Number.isFinite(number) ? number : undefined)
        }} />
    </label>
    <small id={hint}>Count only valid cells strictly above this value. Equal values are excluded.</small>
  </div>
}
