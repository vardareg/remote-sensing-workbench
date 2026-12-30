import type { Definition } from '../api/pipelines'
import { arrange, createNode, graph, type Template } from './graph'

// JSON object order may change in PostgreSQL. Binding order follows the editor's node order.
function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical)
  if (!value || typeof value !== 'object') return value
  return Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))
    .map(([key, item]) => [key, canonical(item)]))
}

export function sameDefinition(a: Definition, b: Definition) {
  if (a.id !== b.id || a.name !== b.name || a.revision !== b.revision) return false
  const normalize = (definition: Definition) => canonical({
    ...definition,
    inputs: definition.inputs.toSorted((x, y) => x.name.localeCompare(y.name)),
    results: definition.results.toSorted((x, y) => x.name.localeCompare(y.name)),
  })
  return JSON.stringify(normalize(a)) === JSON.stringify(normalize(b))
}

export function restore(definition: Definition, choices: Template[]) {
  const nodes = definition.stages.map((stage, index) => {
    const template = choices.find(item =>
      item.kind === stage.reference.kind && item.id === stage.reference.id.value)
    if (!template) throw new Error(`Unavailable stage contract for ${stage.id}.`)
    const node = createNode(template, index + 1)
    node.id = stage.id
    node.data.parameters = stage.parameters
    for (const { target, name } of definition.inputs) {
      if (target.stageId === stage.id) node.data.inputs[target.portName] = name
    }
    for (const { source, name } of definition.results) {
      if (source.stageId !== stage.id) continue
      const results = node.data.results
      results[source.portName] = Object.hasOwn(results, source.portName)
        ? `${results[source.portName]}, ${name}` : name
    }
    return node
  })
  const wires = definition.edges.map(({ id, source, target }) => ({
    id, source: source.stageId, sourceHandle: source.portName,
    target: target.stageId, targetHandle: target.portName,
  }))
  for (const wire of wires) {
    const source = nodes.find(node => node.id === wire.source)
    const target = nodes.find(node => node.id === wire.target)
    if (!source?.data.template.ports.some(port => port.direction === 'OUTPUT' && port.name === wire.sourceHandle)
      || !target?.data.template.ports.some(port => port.direction === 'INPUT' && port.name === wire.targetHandle)) {
      throw new Error(`Unavailable port for binding ${wire.id}. Draft kept.`)
    }
  }
  if (!sameDefinition(definition, { ...definition, ...graph(nodes, wires) })) {
    throw new Error('The editor cannot reproduce every binding in this revision. Draft kept.')
  }
  return { nodes: arrange(nodes, wires), wires }
}
