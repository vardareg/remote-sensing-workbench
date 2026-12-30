import type { Profile } from '../api/results'
import { formatDegree, formatNumber } from '../format'

export function ProfileView({ profile, title, range }: { profile: Profile, title: string, range?: number[] }) {
  const { coordinate, pixel, bands } = profile
  const values = range ?? bands.flatMap(band => band.value === null ? [] : [band.value])
  const min = Math.min(0, ...values)
  const max = Math.max(0, ...values)
  const span = max - min
  const zero = span ? -min / span * 100 : 0
  return (
    <div className="profile">
      <div className="profile-heading">
        <h3>{title}</h3>
        <span className="mono">
          Col {pixel.column}, Row {pixel.row}
        </span>
      </div>
      <small className="mono">
        {formatDegree(coordinate.longitude, 'E', 'W', 4)}, {formatDegree(coordinate.latitude, 'N', 'S', 4)}
      </small>
      <dl aria-label="Prepared raster band values">
        {bands.map(({ name, value }) => {
          const width = value !== null && span ? Math.abs(value) / span * 100 : 0
          return (
            <div key={name}>
              <dt>{name}</dt>
              {span > 0 && value !== null && (
                <div className="band-track" aria-hidden="true">
                  <span style={{ left: `${value < 0 ? zero - width : zero}%`, width: `${width}%` }} />
                  <i style={{ left: `${zero}%` }} />
                </div>
              )}
              <dd className="mono">{formatNumber(value, 4)}</dd>
            </div>
          )
        })}
      </dl>
      {span > 0 && <small>{range ? 'Shared scale' : 'Scale for this pixel'} · {formatNumber(min, 4)} to {formatNumber(max, 4)}</small>}
      <details className="result-id">
        <summary>Profile source</summary>
        <code>{profile.preparedRasterId}</code>
      </details>
    </div>
  )
}
