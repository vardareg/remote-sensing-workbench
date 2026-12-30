import { connectionHint, suggestions } from './guidance'
import { renderToStaticMarkup } from 'react-dom/server'
import { expect, it } from 'vitest'
import type { Contract, Parameter } from '../api/platform'
import { distinguishLabels, draftLabels, fileStem, outputLabel } from './outputLabels'
import { arrange, connect, createNode, freePosition, graph, templates, type Template } from './graph'
import { ParameterField } from './Stage'

const contract: Contract = {
  id: 'raster.prepare', category: 'PROCESSING_ENGINE', parameterSchema: {},
  ports: [
    { name: 'sourceRaster', direction: 'INPUT', type: 'SOURCE_RASTER', required: true },
    { name: 'preparedRaster', direction: 'OUTPUT', type: 'PREPARED_RASTER', required: true },
  ],
}
const preparation: Template = { ...contract, kind: 'capability', label: 'Prepare raster' }
const operation: Parameter = {
  type: 'STRING', required: true, allowedValues: ['NDVI', 'NDWI'],
  defaultValue: 'NDVI', minimum: null, maximum: null,
}
const math: Template = {
  id: 'band-math', label: 'Band math', category: 'ANALYSIS_TOOL', kind: 'plugin',
  parameterSchema: { operation },
  ports: [
    { name: 'raster', direction: 'INPUT', type: 'PREPARED_RASTER', required: true },
    { name: 'result', direction: 'OUTPUT', type: 'DERIVED_RASTER', required: true },
  ],
}

it('builds preparation from the capability independently of provider registration', () => {
  const provider = { ...contract, id: 'mock-engine', displayName: 'Mock', description: '', version: '1', ports: [] }
  for (const plugins of [[], [provider]]) {
    expect(templates({ plugins, capabilities: [contract] })).toEqual([preparation])
  }
  expect(templates({ plugins: [provider], capabilities: [] })).toEqual([])
})

it('places new stages below measured siblings without moving the graph', () => {
  const a = createNode(math, 1)
  const b = createNode(math, 2)
  const c = createNode(math, 3)
  a.measured = { width: 214, height: 350 }
  b.position = { x: 20, y: 400 }
  b.measured = { width: 214, height: 410 }
  c.position = { x: 300, y: 900 }
  expect(freePosition([b, c, a], a.position)).toEqual({ x: 0, y: 846 })
  expect(a.position).toEqual({ x: 0, y: 0 })
})

it('uses the actual operation for copied outputs, including legacy defaults', () => {
  expect(outputLabel('ndvi-2', 'NDWI')).toBe('NDWI 2')
  expect(outputLabel('ndwi-3', 'NDVI', 'NDWI 3')).toBe('NDVI 3')
  expect(outputLabel('ndvi', 'NDWI', ' Wet coast ')).toBe('NDWI · Wet coast')
  expect(fileStem('NDWI · İzmir 2')).toBe('ndwi-izmir-2')
  expect(outputLabel('profile', undefined, 'Point A')).toBe('Point A')
})

it('reports conflicts across aliases, custom labels and normalized filenames', () => {
  const a = createNode(math, 1)
  const b = createNode(math, 2)
  a.data.results.result = 'ndvi'
  b.data.results.result = 'ndwi'
  b.data.parameters.operation = 'NDWI'
  const draft = graph([a, b], [])
  expect(draftLabels(draft, {}).conflicts.size).toBe(0)
  for (const name of [' NDVi ', 'ＮＤＶＩ']) {
    expect([...draftLabels(draft, { ndwi: name }).conflicts]).toEqual(['ndvi', 'ndwi'])
  }
  expect([...draftLabels(draft, { ndwi: 'Original' }).conflicts]).toEqual(['ndwi'])
  b.data.parameters.operation = 'NDVI'
  expect(draftLabels(draft, { ndvi: 'West / bay', ndwi: 'West bay' }).conflicts.size).toBe(2)
})

it('distinguishes previously saved duplicates in the layer picker and download', () => {
  const layers = ['a', 'b', 'c'].map(stageId => ({ stageId, label: 'NDVI', item: { type: 'DERIVED_RASTER' } }))
  distinguishLabels(layers)
  expect(layers.map(layer => fileStem(layer.label))).toEqual(['ndvi', 'ndvi-b', 'ndvi-c'])
})

const wire = {
  id: 'edge-1', source: 'stage-1', sourceHandle: 'preparedRaster',
  target: 'stage-2', targetHandle: 'raster',
}

it('preserves fan-out, typed bindings and independent parameters when rearranged', () => {
  const prepare = createNode(preparation, 1)
  const vegetation = createNode(math, 2)
  const water = createNode(math, 3)
  water.data.parameters.operation = 'NDWI'
  prepare.data.inputs.sourceRaster = 'source'
  water.data.results.result = 'water'
  const nodes = [prepare, vegetation, water]
  const wires = connect([wire], { ...wire, id: 'edge-2', target: water.id })
  const draft = graph(nodes, wires)
  expect(draft.stages[0]).toEqual({
    id: 'stage-1', category: 'PROCESSING_ENGINE', parameters: {},
    reference: { kind: 'capability', id: { value: 'raster.prepare' } },
  })
  expect(draft.stages[1].reference).toEqual({ kind: 'plugin', id: { value: 'band-math' } })
  expect(draft.stages.map(stage => stage.parameters)).toEqual([{}, { operation: 'NDVI' }, { operation: 'NDWI' }])
  expect(draft.inputs).toEqual([{
    name: 'source', type: 'SOURCE_RASTER', target: { stageId: prepare.id, portName: 'sourceRaster' },
  }])
  expect(draft.results).toEqual([{
    name: 'water', type: 'DERIVED_RASTER', source: { stageId: water.id, portName: 'result' },
  }])
  expect(draft.edges).toEqual([vegetation, water].map((stage, i) => ({
    id: 'edge-' + (i + 1),
    source: { stageId: prepare.id, portName: 'preparedRaster' },
    target: { stageId: stage.id, portName: 'raster' },
  })))
  const moved = arrange(nodes, wires)
  expect(moved[1].position.x).toBe(moved[2].position.x)
  expect(moved[1].position.y).not.toBe(moved[2].position.y)
  expect(graph(moved, wires)).toEqual(draft)
})

it('replaces only the connection targeting the same input', () => {
  const other = { ...wire, id: 'other', targetHandle: 'other' }
  const replacement = { ...wire, id: 'new', source: 'stage-3' }
  expect(connect([wire, other], replacement)).toEqual([other, replacement])
})

it('can arrange a cyclic draft without losing stages', () => {
  const nodes = [createNode(preparation, 1), createNode(math, 2)]
  const reverse = { ...wire, id: 'reverse', source: wire.target, target: wire.source }
  expect(arrange(nodes, [wire, reverse]).map(node => node.id)).toEqual(nodes.map(node => node.id))
})

it('renders labelled enum and bounded numeric controls', () => {
  const select = renderToStaticMarkup(
    <ParameterField name="operation" spec={operation} value="NDWI" change={() => {}} />,
  )
  expect(select).toContain('<label>Operation')
  expect(select).toContain('NDVI')
  expect(select).toContain('selected="">NDWI')
  const latitude: Parameter = {
    ...operation, type: 'NUMBER', allowedValues: [], minimum: -90, maximum: 90, defaultValue: null,
  }
  const field = renderToStaticMarkup(
    <ParameterField name="latitude" spec={latitude} value={38.32} change={() => {}} />,
  )
  for (const text of ['latitude', 'type="number"', 'min="-90"', 'max="90"', 'step="any"', '38.32']) {
    expect(field).toContain(text)
  }
})

it('explains sampling coordinates and index choices with accessible hints', () => {
  const field = renderToStaticMarkup(
    <ParameterField stageId="spectral-profile" name="longitude" change={() => {}}
      spec={{ ...operation, type: 'NUMBER', allowedValues: [], minimum: -180, maximum: 180, defaultValue: null }} />,
  )
  expect(field).toContain('Range -180 to 180')
  expect(field).toContain('WGS 84')
  expect(field).toContain('aria-describedby')
  const index = renderToStaticMarkup(
    <ParameterField stageId="band-math" name="operation" spec={operation} change={() => {}} />,
  )
  expect(index).toContain('vegetation')
  expect(index).toContain('water')
  expect(index).toContain('Default NDVI')
})

it('explains reverse drags, external bindings and mismatches with directed catalogue rules', () => {
  const source = preparation.ports[1]
  const target = math.ports[0]
  const rules = [{ source: source.type, target: target.type, compatible: true }]
  const start = { id: 'prepare', port: source, rules }
  expect(connectionHint(start, 'math', target, false)).toBe('Compatible')
  expect(connectionHint({ id: 'math', port: target, rules }, 'prepare', source, false)).toBe('Compatible')
  expect(connectionHint(start, 'math', target, true)).toBe('External input')
  expect(connectionHint(start, 'math', math.ports[1], false)).toBe('Need input')
  expect(connectionHint(start, 'other', preparation.ports[0], false)).toBe('Type mismatch')
  expect(connectionHint(start, 'prepare', preparation.ports[0], false)).toBe('Same stage')
})

it('suggests both derived raster ports and accepts newly registered plugin contracts', () => {
  const join: Template = { ...math, id: 'result-join', ports: ['ndvi', 'ndwi'].map(name =>
    ({ ...math.ports[0], name, type: 'DERIVED_RASTER' })) }
  const rules = [{ source: 'DERIVED_RASTER', target: 'DERIVED_RASTER', compatible: true }]
  expect(suggestions(math, math.ports[1], [join], rules).map(item => item.operation)).toEqual(['NDVI', 'NDWI'])
  const custom = { ...math, id: 'third-party' }
  expect(suggestions(join, join.ports[0], [custom], rules)).toEqual([
    { choice: custom, other: custom.ports[1], operation: undefined },
  ])
})

import { duplicateStage, makesCycle } from './graph'

it('duplicates incoming bindings without redirecting children or sharing settings', () => {
  const nodes = [1,2,3].map(i => createNode(preparation,i))
  nodes[1].id = 'scale'
  nodes[1].data.results.preparedRaster = 'scale'
  const wires = [1,2].map(i => ({ id: 'edge-' + i, source: nodes[i-1].id,
    sourceHandle: 'preparedRaster', target: nodes[i].id, targetHandle: 'sourceRaster' }))
  const draft = duplicateStage(nodes,wires,nodes[1])
  expect(draft.copy.data.results.preparedRaster).toBe('scale-2')
  expect(draft.wires[1]).toBe(wires[1])
  expect(draft.wires[2].target).toBe(draft.copy.id)
  expect(draft.copy.data.parameters).not.toBe(nodes[1].data.parameters)
  expect(makesCycle(wires, nodes[2].id,nodes[0].id)).toBe(true)
  expect(makesCycle(wires,nodes[0].id,nodes[2].id)).toBe(false)
})

it('offers both named change ports for indices without suggesting chained differences or bundle inputs', () => {
  const change: Template = { ...math, id: 'index-change', ports: [
    ...['before', 'after'].map(name => ({ ...math.ports[0], name, type: 'DERIVED_RASTER' })),
    { ...math.ports[1], name: 'difference' },
  ] }
  const join: Template = { ...math, id: 'result-join', ports: [{ ...change.ports[0], name: 'ndvi' }] }
  const rules = [{ source: 'DERIVED_RASTER', target: 'DERIVED_RASTER', compatible: true }]
  expect(suggestions(math, math.ports[1], [change], rules).map(item => item.other.name)).toEqual(['before', 'after'])
  expect(suggestions(change, change.ports[2], [change, join], rules)).toEqual([])
  expect(suggestions(change, change.ports[0], [change, math], rules).map(item => item.choice.id)).toEqual(['band-math'])
})
