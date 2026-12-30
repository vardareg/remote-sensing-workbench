import type { Reading } from './inspection'
import type { RunLayer } from './runLayers'
import type { Metadata } from '../api/results'
import { formatNumber } from '../format'
import { ProfileView } from './ProfileView'
import type { useResultView } from './useResultView'

type Trio = NonNullable<RunLayer['trio']>

function DateReadings({ trios, readings, active }: { trios: Trio[], readings: Reading[], active: string }) {
  const byId = new Map(readings.map(r => [r.id, r]))
  return <div className="change-values">
    <table aria-label="Change at selected location">
      <thead><tr><th>Index</th><th>Before</th><th>After</th><th>Change</th></tr></thead>
      <tbody>{trios.map(({ index, metres, ids }) => <tr key={ids[2]}>
        <th scope="row">{index}<small>{metres} m</small></th>
        {ids.map(id => {
          const reading = byId.get(id)
          const cell = reading?.cell
          const detail = cell ? reading?.label + ' · Col ' + cell.column + ' · Row ' + cell.row + ' · ' + (cell.value ?? 'NoData') : 'Unavailable'
          return <td key={id} title={detail} data-active={active === id}>
            {cell ? formatNumber(cell.value, 4) : '—'}
          </td>
        })}
      </tr>)}</tbody>
    </table>
    <small>dNBR uses before − after. Other changes use after − before.</small>
    {readings.some(r => !r.cell) && <small>— Sample unavailable on this grid.</small>}
  </div>
}

export function PixelInspector({ item, pair, trios = [], source, locating, view, valueSwatch, onOpenLayers, layersActionLabel }: {
  item: Metadata
  pair?: RunLayer['pair']
  trios?: Trio[]
  source?: string
  locating?: boolean
  view: ReturnType<typeof useResultView>
  valueSwatch?: string | null
  onOpenLayers?: () => void
  layersActionLabel?: string
}) {
  const range = pair && [pair.before, pair.after].flatMap(id =>
    view.profiles.get(id)?.bands.flatMap(b => b.value === null ? [] : [b.value]) ?? [])
  const { longitude, latitude, profile, pixel, error, busy, clear, inspect, resetSelection, setLongitude, setLatitude } = view
  return (
    <div className="pixel-inspector">
      {source && !profile && !busy && (
        <p className="inspector-prompt">Click any pixel on the map or enter WGS 84 coordinates below.</p>
      )}
      <div aria-live="polite">
        {busy && !profile && <p role="status">Sampling prepared raster…</p>}
        {error && <p role="alert">{error}</p>}
        {busy && <button type="button" onClick={clear}>Cancel inspection</button>}
        {!!trios.length && !!view.readings?.length &&
          <DateReadings trios={trios} readings={view.readings} active={item.artifactId} />}
        {view.readings?.filter(r => !trios.some(t => t.ids.includes(r.id))).map(({id,label,cell}) => <div key={id} className="index-readout">
          <span className="index-label">{label}
            {cell && item.raster?.srid !== 4326 && <small className="mono">Col {cell.column} · Row {cell.row}</small>}
          </span>
          <strong className="mono">{!cell ? 'Unavailable' : cell.value === null ? 'NoData' : formatNumber(cell.value,6)}</strong>
        </div>)}
        {!view.readings && pixel && (
          <div className="index-readout">
            <span className="index-label">{pixel.band} value</span>
            <div className="index-number">
              {valueSwatch && <i className="value-swatch" style={{ background: valueSwatch }} aria-hidden="true" />}
              <strong className="mono">{pixel.value === null ? 'NoData' : formatNumber(pixel.value, 6)}</strong>
            </div>
          </div>
        )}
        {profile && (
          <>
            {pair ? [pair.before, pair.after].map((id, i) => {
              const dated = view.profiles.get(id)
              const title = i ? 'After · ' + pair.end : 'Before · ' + pair.start
              return dated ? <ProfileView key={id} title={title} profile={dated} range={range} /> :
                !busy && <p key={id}>{title} · Profile unavailable</p>
            }) : <ProfileView title="Prepared bands" profile={profile} />}
            <div className="inspector-actions">
              <button type="button" className="outline" onClick={clear}>Clear selection</button>
              {onOpenLayers && (
                <button type="button" className="text-action" onClick={onOpenLayers}>
                  {layersActionLabel ?? 'Compare & LUT settings'}
                </button>
              )}
            </div>
          </>
        )}
      </div>

      {onOpenLayers && !profile && (
        <div className="inspector-actions">
          <button type="button" className="text-action" onClick={onOpenLayers}>
            {layersActionLabel ?? 'Compare & LUT settings'}
          </button>
        </div>
      )}

      {source ? (
        <form className="coord-form" onSubmit={event => {
          event.preventDefault()
          void inspect({ longitude: Number(longitude), latitude: Number(latitude) })
        }}>
          <div className="coord-inputs">
            <label>
              Longitude
              <input name="longitude" autoComplete="off" type="number" required step="any"
                placeholder="26.625…" value={longitude}
                onChange={event => {
                  resetSelection()
                  setLongitude(event.target.value)
                }} />
            </label>
            <label>
              Latitude
              <input name="latitude" autoComplete="off" type="number" required step="any"
                placeholder="38.320…" value={latitude}
                onChange={event => {
                  resetSelection()
                  setLatitude(event.target.value)
                }} />
            </label>
          </div>
          <button type="submit" className="outline" disabled={busy}>
            {busy ? 'Inspecting…' : 'Inspect coordinate'}
          </button>
        </form>
      ) : !locating && (
        <p className="inspector-prompt">
          {item.type === 'SOURCE_RASTER'
            ? 'This is an unprocessed layer. Select a prepared or index layer to inspect bands.'
            : 'Cannot identify a single prepared raster for this layer in this run. Pixel inspection is unavailable.'}
        </p>
      )}
    </div>
  )
}
