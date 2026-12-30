import { expect, it } from 'vitest'
import type { Definition } from '../api/pipelines'
import { createGraphSelector, createNode, graph, type Template } from './graph'
import { restore, sameDefinition } from './revision'
import { incompatible, mapIssues } from './validation'

const template: Template = {
  id: 'raster.prepare', category: 'PROCESSING_ENGINE', kind: 'capability', label: 'Prepare',
  parameterSchema: {},
  ports: [
    { name: 'source', direction: 'INPUT', type: 'SOURCE_RASTER', required: true },
    { name: 'prepared', direction: 'OUTPUT', type: 'PREPARED_RASTER', required: true },
  ],
}
const tool: Template = {
  ...template, id: 'profile', category: 'ANALYSIS_TOOL', kind: 'plugin',
  ports: [
    { name: 'raster', direction: 'INPUT', type: 'PREPARED_RASTER', required: true },
    { name: 'profile', direction: 'OUTPUT', type: 'SPECTRAL_PROFILE', required: true },
  ],
}
const nodes = [createNode(template, 1), createNode(tool, 2)]
nodes[0].data.inputs.source = 'image'
nodes[1].data.results.profile = 'result'
nodes[1].data.parameters = { latitude: 38.32, longitude: 26.625 }
const wire = {
  id: 'connection', source: 'stage-1', sourceHandle: 'prepared', target: 'stage-2', targetHandle: 'raster',
}
const definition: Definition = {
  id: 'test', revision: 3, name: 'Test', parameters: { flag: false }, ...graph(nodes, [wire]),
}

it('round trips named endpoints, IDs, parameters, references and boundary bindings', () => {
  const restored = restore(definition, [tool, template])
  expect({ ...definition, ...graph(restored.nodes, restored.wires) }).toEqual(definition)
  expect(restored.nodes[0].data.template.kind).toBe('capability')
  expect(restored.wires).toEqual([wire])
})

it('detects changed bindings and refuses a lossy restore', () => {
  const changed = structuredClone(definition)
  changed.edges[0].target.portName = 'other'
  expect(sameDefinition(definition, changed)).toBe(false)
  expect(() => restore(changed, [template, tool])).toThrow('Unavailable port')
  changed.edges[0].target.portName = 'raster'
  changed.inputs[0].target.portName = 'missing'
  expect(() => restore(changed, [template, tool])).toThrow('binding')
  expect(() => restore(definition, [tool])).toThrow('Unavailable')
})

it('uses the directed catalogue matrix for immediate feedback', () => {
  const rule = { source: 'PREPARED_RASTER', target: 'PREPARED_RASTER', compatible: true }
  const byId = new Map(nodes.map(node => [node.id, node]))
  expect(incompatible(wire, byId, [rule])).toBeUndefined()
  expect(incompatible(wire, byId, [{ ...rule, compatible: false }])).toContain('Cannot connect')
})

it('maps cycles, parameter issues, missing ports and escaped names to editor controls', () => {
  const draft = structuredClone(nodes)
  draft[0].data.inputs.source = 'a/b~c'
  const issues = [
    'edges/connection', 'stages/stage-2/parameters/latitude', 'stages/stage-2/ports/raster',
    'inputs/a~1b~0c/target', 'results/result', 'id',
  ].map(location => ({ code: 'INVALID', location, message: location }))
  const mapped = mapIssues(issues, draft, [wire])
  expect(mapped.edges.has('connection')).toBe(true)
  expect(mapped.fields.get('ports/stage-1/source')).toEqual(['inputs/a~1b~0c/target'])
  expect(mapped.fields.get('ports/stage-2/profile')).toEqual(['results/result'])
  expect(mapped.fields.get('ports/stage-2/raster')).toEqual(['edges/connection', 'stages/stage-2/ports/raster'])
  expect(mapped.fields.has('parameters/stage-2/latitude')).toBe(true)
  expect(mapped.fields.has('id')).toBe(true)
})

it('preserves multiple terminal names bound to one output and maps errors on each name', () => {
  const aliased = structuredClone(definition)
  aliased.results.push({ ...aliased.results[0], name: 'second' })
  const restored = restore(aliased, [template, tool])
  expect(graph(restored.nodes, restored.wires).results).toEqual(aliased.results)
  const issue = { code: 'DUPLICATE_ID', location: 'results/second', message: 'Duplicate result' }
  expect(mapIssues([issue], restored.nodes, restored.wires).fields.get('ports/stage-2/profile'))
    .toEqual([issue.message])
})

it('links an empty alias to its output while keeping missing results global', () => {
  const draft = structuredClone(nodes)
  draft[1].data.results.profile = 'ndvi, '
  draft[0].data.results.prepared = ''
  const issue = { code: 'INVALID_ID', location: 'results/', message: 'Invalid name' }
  const mapped = mapIssues([issue, { ...issue, location: 'results', code: 'NO_RESULTS' }], draft, [wire])
  expect(mapped.targets.get('results/')).toEqual({ stage: 'stage-2', field: 'ports/stage-2/profile' })
  expect(mapped.fields.has('ports/stage-1/prepared')).toBe(false)
  expect(mapped.targets.has('results')).toBe(false)
})

it('reuses the graph for layout changes but invalidates it on edits and rewiring', () => {
  const select = createGraphSelector()
  const edges = [wire]
  const initial = select(nodes, edges)
  const moved = nodes.map(node => ({ ...node, selected: true, position: { x: 30, y: 42 } }))
  expect(select(moved, edges)).toBe(initial)
  const edited = moved.map(node => ({ ...node, data: { ...node.data, parameters: { latitude: 42 } } }))
  expect(select(edited, edges).stages[1].parameters).toEqual({ latitude: 42 })
  expect(select(edited, []).edges).toEqual([])
  expect(select(edited.toReversed(), edges).stages[0].id).toBe(nodes[1].id)
})

it('keeps a mismatched legacy wire editable without rewriting aliases or plugin settings', () => {
  const custom = { ...tool, id: 'custom-profile', label: 'Custom profile' }
  const draft = structuredClone(nodes)
  draft[1].data.template = custom
  draft[1].data.results.profile = 'profile, backup'
  draft[1].data.parameters.precision = 0.125
  const invalid = { ...wire, source: 'stage-2', sourceHandle: 'profile', target: 'stage-1', targetHandle: 'source' }
  draft[0].data.inputs = {}
  const saved = { ...definition, ...graph(draft, [invalid]) }
  const restored = restore(saved, [template, custom])
  expect(incompatible(restored.wires[0], new Map(restored.nodes.map(n => [n.id, n])), [])).toContain('Cannot connect')
  expect({ ...saved, ...graph(restored.nodes, restored.wires) }).toEqual(saved)
  const repaired = { ...saved, ...graph(restored.nodes, [wire]) }
  expect(repaired.results).toEqual(saved.results)
  expect(repaired.stages).toEqual(saved.stages)
  expect(restore(repaired, [template, custom]).wires).toEqual([wire])
})
