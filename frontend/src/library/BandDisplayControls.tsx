import {
  cirPreset,
  matchesPreset,
  trueColorPreset,
  type BandDisplayState,
} from './bandDisplay'

const CHANNELS = [
  ['r', 'Red (R)', '#A13328'],
  ['g', 'Green (G)', '#1E6B4F'],
  ['b', 'Blue (B)', '#1C5B8C'],
] as const

export function ColorPresets({ bands, value, onChange }: {
  bands: readonly string[]
  value: BandDisplayState
  onChange: (next: BandDisplayState) => void
}) {
  const rgb = trueColorPreset(bands)
  const cir = cirPreset(bands)
  if (!rgb && !cir) return null
  return <div className="band-presets">
    {rgb && <button type="button" className="preset-btn" aria-pressed={matchesPreset(value, rgb)}
      onClick={() => onChange({ ...value, mode: 'composite', ...rgb })}>True color</button>}
    {cir && <button type="button" className="preset-btn" aria-pressed={matchesPreset(value, cir)}
      onClick={() => onChange({ ...value, mode: 'composite', ...cir })}>Infrared</button>}
  </div>
}

export function BandDisplayControls({ bands, value, onChange, hidePresets, title = 'Band display' }: {
  bands: readonly string[]
  value: BandDisplayState
  onChange: (next: BandDisplayState) => void
  title?: string
  hidePresets?: boolean
}) {
  if (bands.length < 2) return null
  const cir = cirPreset(bands)
  const trueColor = trueColorPreset(bands)
  const hasTrueColor = !!trueColor
  const hasCir = !!cir
  return (
    <div className="band-controls">
      <div className="band-controls-header">
        <strong>{title}</strong>
        {!hidePresets && <ColorPresets bands={bands} value={value} onChange={onChange} />}
      </div>
      <div className="segmented" role="group" aria-label="Preview mode">
        <button type="button" aria-pressed={value.mode === 'single'}
          onClick={() => onChange({ ...value, mode: 'single' })}>
          Single band
        </button>
        <button type="button" aria-pressed={value.mode === 'composite'}
          onClick={() => onChange({ ...value, mode: 'composite' })}>
          Composite RGB
        </button>
      </div>
      {value.mode === 'single' ? (
        <>
          <div className="band-chip-row" role="group" aria-label="Select band">
            {bands.map(band => (
              <button type="button" key={band} className="band-chip"
                aria-pressed={value.band === band}
                onClick={() => onChange({ ...value, band })}>
                {band}
              </button>
            ))}
          </div>
          <small>
            {value.stretch === 'shared'
              ? `Stretches ${value.band} on the shared min to max scale across all bands in this file.`
              : `Stretches ${value.band} min to max in grayscale.`}
          </small>
        </>
      ) : (
        <>
          <div className="channel-grid">
            {CHANNELS.map(([key, label, dot]) => (
              <label key={key} className="channel-row">
                <span className="channel-name">
                  <i style={{ background: dot }} aria-hidden="true" />
                  {label}
                </span>
                <select name={`channel-${key}`} value={value[key]}
                  onChange={event => onChange({ ...value, [key]: event.target.value })}>
                  {bands.map(band => <option key={band} value={band}>{band}</option>)}
                </select>
              </label>
            ))}
          </div>
          <small>
            {hasTrueColor
              ? value.stretch === 'shared'
                ? 'All channels share one min to max scale across all bands in this file.'
                : 'Each channel stretches independently from min to max.'
              : hasCir
                ? value.stretch === 'shared'
                  ? 'False-color composite. No blue band exists in this file. Shared scale across all bands.'
                  : 'False-color composite. No blue band exists in this file.'
                : value.stretch === 'shared'
                  ? 'All channels share one min to max scale across all bands in this file.'
                  : 'Each assigned channel stretches independently from min to max.'}
          </small>
        </>
      )}
      <div className="segmented" role="group" aria-label="Stretch mode">
        <button type="button" aria-pressed={value.stretch === 'band'}
          onClick={() => onChange({ ...value, stretch: 'band' })}>
          Per-band
        </button>
        <button type="button" aria-pressed={value.stretch === 'shared'}
          onClick={() => onChange({ ...value, stretch: 'shared' })}>
          Shared scale
        </button>
      </div>
      <small className="preview-note">Preview only. Changing bands or stretch does not alter source data or analysis outputs.</small>
    </div>
  )
}
