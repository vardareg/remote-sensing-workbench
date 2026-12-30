import { createContext, memo, useContext, useId } from 'react'
import { Handle, Position, type NodeProps } from '@xyflow/react'
import type { Parameter, Value } from '../api/platform'
import { formatParameterLabel } from '../format'
import type { StageNode } from './graph'
import { connectionHint, type DragOrigin } from './guidance'
import { ThresholdField } from './ThresholdField'
import { StageIcon } from './StageIcon'

export const DragContext = createContext<DragOrigin | undefined>(undefined)

const Stage = memo(function Stage({ data, id }: NodeProps<StageNode>) {
  const origin = useContext(DragContext)
  const hints = origin ? data.template.ports.map(port => {
    const input = port.direction === 'INPUT'
    const bindings = input ? data.inputs : data.results
    const bound = Object.hasOwn(bindings, port.name) && !!bindings[port.name]
    return connectionHint(origin, id, port, bound)
  }) : []
  const isOriginNode = origin?.id === id
  const hasMatch = hints.includes('Compatible')
  return (
    <div className="stage"
      data-dragging={origin && !isOriginNode ? 'true' : undefined}
      data-has-match={origin && !isOriginNode ? (hasMatch ? 'true' : 'false') : undefined}>
      <div className="stage-title">
        <StageIcon template={data.template} />
        <div><strong>{data.template.id === 'band-math' && data.parameters.operation
          ? String(data.parameters.operation) : data.template.label}</strong><small className="mono">{id}</small></div>
      </div>
      {data.template.ports.map((port, idx) => {
        const input = port.direction === 'INPUT'
        const bindings = input ? data.inputs : data.results
        const binding = Object.hasOwn(bindings, port.name) ? bindings[port.name] : ''
        const hint = hints[idx]
        const match = hint === 'Compatible'
        return (
          <div className={input ? 'port' : 'port output'} key={port.name}
            title={hint && !match ? hint : undefined}
            data-match={hint ? (match ? 'true' : 'false') : undefined}>
            <Handle id={port.name} type={input ? 'target' : 'source'}
              position={input ? Position.Left : Position.Right}
              isConnectable={!input || !binding}
              aria-hidden="true" />
            <span className="sr-only">{input ? 'Input port ' : 'Output port '}</span>
            {port.name}
            {match ? (
              <small className="port-hint-match">Compatible</small>
            ) : !origin && (
              <small className="mono">{port.type}</small>
            )}
            {binding && <b>{input ? 'Input' : 'Result'}: {binding}</b>}
          </div>
        )
      })}
      {Object.entries(data.parameters).map(([name, value]) => (
        <div className="stage-value" key={name}>{formatParameterLabel(name)}: {name === 'polygon' && ['sentinel2-l2a', 'landsat-c2-l2'].includes(data.template.id)
          ? String(value).split(',').length + ' vertices' : String(value)}</div>
      ))}
    </div>
  )
})

export const nodeTypes = { stage: Stage }

export function ParameterField({ stageId, name, spec, value, change, errorId, reasons }: {
  reasons?: Record<string,string>
  stageId?: string
  errorId?: string
  name: string
  spec: Parameter
  value?: Value
  change: (value?: Value) => void
}) {
  const options = spec.allowedValues.length ? spec.allowedValues
    : spec.type === 'BOOLEAN' ? [true, false] : []
  const numeric = spec.type === 'NUMBER' || spec.type === 'INTEGER'
  const hintId = useId()
  if (stageId === 'threshold-area' && name === 'threshold' && spec.type === 'NUMBER') {
    return <ThresholdField errorId={errorId} value={typeof value === 'number' ? value : undefined} change={change} />
  }
  const satellite = stageId === 'sentinel2-l2a' || stageId === 'landsat-c2-l2'
  const hint = [
    satellite && name === 'polygon' &&
      'Use Edit area to update all bounds. Each vertex is easting and northing separated by a space. Separate vertices with commas.',
    satellite && name === 'fullScene' &&
      'Full scene requires all four tile edges. Choose Full scene in Basic to fill them automatically.',
    stageId === 'band-math' && name === 'operation' &&
      'NDVI shows vegetation, NDWI open water, NDMI vegetation moisture and NBR the normalized burn ratio. For Sentinel-2, connect NDMI and NBR to a separate 20 m preparation.',
    stageId === 'spectral-profile' && name === 'longitude' &&
      'WGS 84 degrees inside the image. Example: 26.625.',
    stageId === 'spectral-profile' && name === 'latitude' &&
      'WGS 84 degrees inside the image. Example: 38.32.',
    spec.type === 'INTEGER' && 'Whole numbers only.',
    spec.minimum != null && spec.maximum != null ? `Range ${spec.minimum} to ${spec.maximum}.`
      : spec.minimum != null ? `Minimum ${spec.minimum}.` : spec.maximum != null && `Maximum ${spec.maximum}.`,
    spec.defaultValue != null && `Default ${spec.defaultValue}.`,
  ].filter(Boolean).join(' ')
  const feedback = {
    'aria-invalid': !!errorId,
    'aria-describedby': [errorId, hint && hintId].filter(Boolean).join(' ') || undefined,
  }
  return (
    <>
      <label>
        {formatParameterLabel(name)}{spec.required ? '' : ' (optional)'}
        {options.length ? (
          <select {...feedback} name={name} required={spec.required} value={value == null ? '' : String(value)}
            onChange={event => change(options.find(option => String(option) === event.target.value))}>
            <option value="">Choose a value</option>
            {options.map(option => {
              const reason = name === 'operation' && reasons?.[stageId + '/' + option]
              return <option key={String(option)} value={String(option)} disabled={!!reason}>
                {String(option)}{reason ? ' · ' + reason : ''}
              </option>
            })}
          </select>
        ) : (
          <input {...feedback} name={name} autoComplete="off" type={numeric ? 'number' : 'text'} required={spec.required}
            min={spec.minimum ?? undefined} max={spec.maximum ?? undefined}
            step={numeric ? (spec.type === 'INTEGER' ? 1 : 'any') : undefined}
            value={typeof value === 'number' ? (Number.isFinite(value) ? value : '') : String(value ?? '')}
            onChange={({ target }) => {
              if (target.value === '') { change(undefined); return }
              if (numeric) {
                const parsed = target.valueAsNumber
                change(Number.isFinite(parsed) ? parsed : undefined)
                return
              }
              change(target.value)
            }} />
        )}
      </label>
      {hint && <small id={hintId}>{hint}</small>}
    </>
  )
}
