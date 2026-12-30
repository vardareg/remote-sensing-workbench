import type { Compatibility, Port } from '../api/platform'
import type { Template } from './graph'

export function compatible(source: Port, target: Port, rules: Compatibility[]) {
  return source.direction === 'OUTPUT' && target.direction === 'INPUT' &&
    rules.some(rule => rule.source === source.type && rule.target === target.type && rule.compatible)
}

// The two index inputs share a raster type. Preserve their meaning when wiring a new stage.
export function bundleIndex(template: Template, port: Port) {
  if (port.requiredIndex) return port.requiredIndex
  if (template.id === 'result-join' && (port.name === 'ndvi' || port.name === 'ndwi')) {
    return port.name.toUpperCase()
  }
}

export function suggestions(template: Template, port: Port, choices: Template[], rules: Compatibility[]) {
  const before = port.direction === 'INPUT'
  return choices.flatMap(choice => choice.ports.flatMap(other => {
    if (!(before ? compatible(other, port, rules) : compatible(port, other, rules))) return []
    const source = before ? choice.id : template.id
    const target = before ? template.id : choice.id
    if (target === 'index-change' && source !== 'band-math') return []
    if (target === 'result-join' && source === 'index-change') return []
    const index = before ? bundleIndex(template, port) : bundleIndex(choice, other)
    const math = before ? choice : template
    const operation = math.id === 'band-math' && index &&
      math.parameterSchema.operation?.allowedValues.includes(index) ? index : undefined
    return [{ choice, other, operation }]
  }))
}

export type DragOrigin = { id: string, port: Port, rules: Compatibility[] }

export function connectionHint(origin: DragOrigin, id: string, port: Port, bound: boolean) {
  if (origin.id === id && origin.port === port) return
  if (origin.id === id) return 'Same stage'
  if (origin.port.direction === port.direction) return port.direction === 'INPUT' ? 'Need output' : 'Need input'
  if (port.direction === 'INPUT' && bound) return 'External input'
  const [source, target] = port.direction === 'INPUT' ? [origin.port, port] : [port, origin.port]
  return compatible(source, target, origin.rules) ? 'Compatible' : 'Type mismatch'
}
