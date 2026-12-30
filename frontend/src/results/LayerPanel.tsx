import { useCallback, useEffect, useId, useRef, useState } from 'react'
import type { Metadata, Profile } from '../api/results'
import { statistics } from '../api/results'
import { formatNumber, formatPackageSize } from '../format'
import { BandDisplayControls } from '../library/BandDisplayControls'
import type { BandDisplayState } from '../library/bandDisplay'
import { Resource, useResource } from '../Resource'
import { fileStem } from '../workflow/outputLabels'
import { scaleDescription, type LutScale, type Palette, type ScaleMode } from './lut'

export type Layer = { label: string, url: string, bandNames?: string[], isMultiband?: boolean }

export function pointCsv({ coordinate, pixel, bands }: Profile) {
  const quote = (name: string) => {
    const safe = /^[\s\p{Cc}]*[=+@\-＝＋＠－]|^[\t\r\n]/u.test(name) ? "'" + name : name
    return '"' + safe.replaceAll('"', '""') + '"'
  }
  return ['longitude,latitude,column,row,band,value', ...bands.map(({ name, value }) =>
    [coordinate.longitude, coordinate.latitude, pixel.column, pixel.row, quote(name), value ?? 'NoData'].join(','),
  )].join('\r\n') + '\r\n'
}

function downloadBlob(content: string, mime: string, filename: string) {
  const blob = new Blob([content], { type: mime })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

export function ExportMenu({ item, profile, previewUrl, numericUrl, label = 'layer' }: {
  item: Metadata, profile?: Profile, previewUrl?: string | null, numericUrl?: string, label?: string
}) {
  const [open, setOpen] = useState(false)
  const root = useRef<HTMLDivElement>(null)
  const triggerRef = useRef<HTMLButtonElement>(null)
  const downloadUrl = previewUrl === undefined ? item.previewUrl : previewUrl
  const slug = fileStem(label)
  function close() {
    setOpen(false)
    triggerRef.current?.focus()
  }

  useEffect(() => {
    if (!open) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') close()
    }
    const onPointer = (event: MouseEvent) => {
      if (root.current && !root.current.contains(event.target as Node)) setOpen(false)
    }
    window.addEventListener('keydown', onKey)
    window.addEventListener('mousedown', onPointer)
    return () => {
      window.removeEventListener('keydown', onKey)
      window.removeEventListener('mousedown', onPointer)
    }
  }, [open])

  return (
    <div className="export" ref={root}>
      <button ref={triggerRef} type="button" className="outline" aria-expanded={open}
        onClick={() => setOpen(v => !v)}>
        Export
      </button>
      {open && (
        <div className="export-popover" role="group" aria-label="Export options">
          {numericUrl && (
            <a href={numericUrl} download onClick={close}>
              Numeric GeoTIFF · {label}
              <small>Full resolution{item.sizeBytes !== undefined && ' · ' + formatPackageSize(item.sizeBytes)}</small>
            </a>
          )}
          {downloadUrl && (
            <a href={downloadUrl} download={`${slug}-preview.png`} onClick={close}>
              Layer preview (PNG) · {label}
            </a>
          )}
          {profile ? (
            <button type="button" onClick={() => {
              downloadBlob(
                pointCsv(profile),
                'text/csv;charset=utf-8',
                `pixel-${profile.pixel.column}-${profile.pixel.row}.csv`,
              )
              close()
            }}>
              Selected pixel bands (CSV)
            </button>
          ) : (
            <button type="button" disabled>Selected pixel bands (CSV)</button>
          )}
        </div>
      )}
    </div>
  )
}

export function LayerPanel({
  dateRole,
  scale,
  band,
  label,
  isDerived,
  hasLut,
  palette,
  setPalette,
  scaleMode,
  setScaleMode,
  primaryBands,
  primaryDisplay,
  setPrimaryDisplay,
  layers,
  visible,
  show,
  opacity,
  fade,
  comparison,
  compare,
  split,
  slide,
  compareLabel,
  compareBands,
  compareDisplay,
  setCompareDisplay,
  showGrid,
  gridAvailable,
  setShowGrid,
}: {
  label: string
  scale: LutScale | null
  band: string
  dateRole?: 'before' | 'after' | 'difference'
  isDerived: boolean
  hasLut: boolean
  palette: Palette
  setPalette: (p: Palette) => void
  scaleMode: ScaleMode
  setScaleMode: (s: ScaleMode) => void
  primaryBands: readonly string[]
  primaryDisplay?: BandDisplayState
  setPrimaryDisplay?: (next: BandDisplayState) => void
  layers: Layer[]
  visible: boolean
  show: (value: boolean) => void
  opacity: number
  fade: (value: number) => void
  comparison: string
  compare: (value: string) => void
  split: number
  slide: (value: number) => void
  compareLabel?: string
  compareBands?: readonly string[]
  compareDisplay?: BandDisplayState
  setCompareDisplay?: (next: BandDisplayState) => void
  gridAvailable: boolean
  showGrid: boolean
  setShowGrid: (v: boolean) => void
}) {
  const gridHint = useId()
  const opacityId = useId()
  const splitId = useId()
  const multibandLayers = layers.filter(layer => layer.isMultiband && (layer.bandNames?.length ?? 0) >= 2)
  return (
    <div className="layer-panel">
      {isDerived && hasLut && (
        <>
          <div className="panel-block">
            <strong className="block-title">{label} display palette</strong>
            <div className="segmented" role="group" aria-label="Color palette">
              <button type="button" aria-pressed={palette === 'lut'} onClick={() => setPalette('lut')}>
                Scientific LUT
              </button>
              <button type="button" aria-pressed={palette === 'gray'} onClick={() => setPalette('gray')}>
                Grayscale
              </button>
            </div>
          </div>

          <div className="panel-block">
            <strong className="block-title">Color scale</strong>
            <div className="segmented" role="group" aria-label="Color scale range">
              <button type="button" aria-pressed={scaleMode === 'fixed'} onClick={() => setScaleMode('fixed')}>
                {dateRole === 'difference' ? 'Fixed −2…+2' : 'Fixed −1…+1'}
              </button>
              <button type="button" disabled={!!dateRole} aria-pressed={scaleMode === 'auto'} onClick={() => setScaleMode('auto')}>
                Auto min–max
              </button>
            </div>
            <small role="status">{scaleDescription(band, palette, scaleMode, scale, dateRole)}</small>
          </div>
        </>
      )}

      {!isDerived && primaryDisplay && setPrimaryDisplay && primaryBands.length >= 2 && (
        <div className="panel-block">
          <BandDisplayControls title={`${label} band display`} bands={primaryBands}
            value={primaryDisplay} onChange={setPrimaryDisplay} />
        </div>
      )}

      <div className="panel-block">
        <label className="inline-check">
          <input type="checkbox" checked={visible} onChange={e => show(e.target.checked)} />
          <span>Show {label}</span>
        </label>
        <div className="range-field">
          <span><label htmlFor={opacityId}>Opacity</label><output htmlFor={opacityId} className="mono">{opacity}%</output></span>
          <input id={opacityId} type="range" min={0} max={100} disabled={!visible} value={opacity}
            onChange={e => fade(e.target.valueAsNumber)} />
        </div>
        <label className="inline-check">
          <input type="checkbox" checked={showGrid} disabled={!gridAvailable}
            aria-describedby={gridAvailable ? undefined : gridHint} onChange={e => setShowGrid(e.target.checked)} />
          <span>Show pixel grid</span>
        </label>
        {!gridAvailable && <small id={gridHint}>Pixel grid is available for images up to 64 × 64 pixels.</small>}
        {(!visible || opacity === 0) && (
          <small role="status">Layer hidden; map pixel click inspection is paused.</small>
        )}
      </div>

      <div className="panel-block">
        {layers.length > 0 ? (
          <>
            <label className="select-field">
              Compare with
              <select name="compareLayer" value={comparison} onChange={e => compare(e.target.value)}>
                <option value="">No comparison</option>
                {layers.map(layer => <option key={layer.url} value={layer.url}>{layer.label}</option>)}
              </select>
            </label>
            {isDerived && !comparison && multibandLayers.length > 0 && (
              <>
                <small>Compare with a multiband layer to view or reassign RGB bands.</small>
                <div className="compare-quick-row">
                  {multibandLayers.map(layer => (
                    <button type="button" key={layer.url} className="outline"
                      onClick={() => compare(layer.url)}>
                      Compare {layer.label}
                    </button>
                  ))}
                </div>
              </>
            )}
            {comparison && (
              <>
                <div className="range-field">
                  <span><label htmlFor={splitId}>Split position</label><output htmlFor={splitId} className="mono">{split}%</output></span>
                  <input id={splitId} type="range" min={0} max={100} value={split} onChange={e => slide(e.target.valueAsNumber)} />
                </div>
                <small>{dateRole ? 'Inspect both dates at the same geographic point.' : <>Pixel inspection always reads {label}’s prepared bands.</>}</small>
                {compareBands && compareBands.length >= 2 && compareDisplay && setCompareDisplay && (
                  <div className="compare-bands">
                    <BandDisplayControls
                      title={compareLabel ? `${compareLabel} band display` : 'Band display'}
                      bands={compareBands} value={compareDisplay} onChange={setCompareDisplay} />
                  </div>
                )}
              </>
            )}
          </>
        ) : (
          <small>No matching comparison grid available.</small>
        )}
      </div>
    </div>
  )
}

export function histogramBoundary(value: number | null, step: number) {
  if (value === null) return 'NoData'
  if (!step) return String(value)
  const digits = Math.max(0, Math.ceil(-Math.log10(step)) + 1)
  if (digits > 15) return String(value)
  return String(Number(value.toFixed(digits)))
}

function Distribution({ id }: { id: string }) {
  const load = useCallback((signal: AbortSignal) => statistics(id, signal), [id])
  const resource = useResource(load)
  const [activeBin, setActiveBin] = useState<number>()
  return (
    <Resource {...resource} label="statistics">
      {data => {
        const maxCount = data.histogram.length ? Math.max(...data.histogram, 1) : 1
        const span = data.min !== null && data.max !== null ? data.max - data.min : 0
        const boundary = (value: number | null) => histogramBoundary(value, span / data.histogram.length)
        const zeroPct = data.min !== null && data.max !== null && data.min < 0 && data.max > 0
          ? -data.min / span * 100
          : null
        const binLabel = (index: number) => {
          if (data.min === null || data.max === null || !data.histogram.length) return ''
          const lo = data.min + (span * index) / data.histogram.length
          const hi = data.min + (span * (index + 1)) / data.histogram.length
          const range = span ? `${boundary(lo)} to ${boundary(hi)}` : boundary(lo)
          const count = data.histogram[index]
          return `${range}: ${count} ${count === 1 ? 'cell' : 'cells'}`
        }
        return (
          <div className="distribution">
            <h4>{data.band} distribution</h4>
            <small>{data.valid} valid, {data.missing} NoData</small>
            {data.valid > 0 && (
              <>
                <div className="histogram" role="group" aria-label={`${data.band} histogram`}>
                  {data.histogram.map((count, i) => (
                    <button type="button" key={i}
                      className={`hist-bar${count === 0 ? ' empty' : ''}`}
                      aria-label={binLabel(i)}
                      aria-pressed={activeBin === i}
                      onMouseEnter={() => setActiveBin(i)}
                      onFocus={() => setActiveBin(i)}
                      onClick={() => setActiveBin(i)}>
                      <span style={{ height: count === 0 ? '0%' : `${Math.max(2, count / maxCount * 100)}%` }} aria-hidden="true" />
                    </button>
                  ))}
                </div>
                {data.min !== null && data.max !== null && (
                  <div className="hist-axis mono" aria-hidden="true">
                    <span>{boundary(data.min)}</span>
                    {zeroPct !== null && (
                      <span className="hist-zero" style={{ left: `${zeroPct}%` }}>
                        {zeroPct >= 20 && zeroPct <= 80 && '0'}
                      </span>
                    )}
                    <span>{boundary(data.max)}</span>
                  </div>
                )}
                <small className="mono hist-readout" aria-live="polite">
                  {activeBin !== undefined && activeBin < data.histogram.length
                    ? binLabel(activeBin)
                    : 'Focus or hover a bar for bin count.'}
                </small>
                <div className="stats">
                  <span>Min <strong className="mono">{formatNumber(data.min, 4)}</strong></span>
                  <span>Mean <strong className="mono">{formatNumber(data.mean, 4)}</strong></span>
                  <span>Max <strong className="mono">{formatNumber(data.max, 4)}</strong></span>
                </div>
              </>
            )}
          </div>
        )
      }}
    </Resource>
  )
}

export function LayerInfo({ item, hidden }: { item: Metadata, hidden?: boolean }) {
  const grid = item.raster!
  return (
    <div className="layer-info" hidden={hidden}>
      <dl className="meta-grid">
        <dt>Projection</dt><dd className="mono">EPSG:{grid.srid}</dd>
        <dt>Dimensions</dt><dd className="mono">{grid.width} × {grid.height} px</dd>
        <dt>Bands</dt><dd>{grid.bandNames?.join(', ') ?? 'First band'}</dd>
      </dl>
      {item.type === 'DERIVED_RASTER' && <Distribution id={item.artifactId} />}
    </div>
  )
}
