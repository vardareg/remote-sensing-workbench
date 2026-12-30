import { renderToStaticMarkup } from 'react-dom/server'
import { expect, it } from 'vitest'
import type { Catalogue, Port } from '../api/platform'
import type { Analysis } from '../api/library'
import { createNode, graph, templates } from './graph'
import { restore, sameDefinition } from './revision'
import { analysisState, guidedContracts, guidedGraph, reconnect, toggleExplore, toggleIndex, type Guided } from './guided'
import { GuidedWorkflow } from './GuidedWorkflow'

function ports(input: string, source: string, output: string, target: string): Port[] {
  return [
    { name: input, type: source, direction: 'INPUT', required: true },
    { name: output, type: target, direction: 'OUTPUT', required: true },
  ]
}
const plugin = { version: '1', description: 'Example', displayName: 'Example' }
const catalogue: Catalogue = {
  plugins: [
    { ...plugin, id: 'generic-geotiff-ingestor', category: 'DATA_INGESTOR', parameterSchema: {},
      ports: ports('upload', 'UPLOADED_GEOTIFF', 'sourceRaster', 'SOURCE_RASTER') },
    { ...plugin, id: 'band-math', category: 'ANALYSIS_TOOL',
      parameterSchema: { operation: { type: 'STRING', defaultValue: null, allowedValues: ['NDVI', 'NDWI'],
        minimum: null, maximum: null, required: true } },
      ports: ports('raster', 'PREPARED_RASTER', 'result', 'DERIVED_RASTER') },
  ],
  capabilities: [{ id: 'raster.prepare', category: 'PROCESSING_ENGINE', parameterSchema: {},
    ports: ports('sourceRaster', 'SOURCE_RASTER', 'preparedRaster', 'PREPARED_RASTER') }],
  providers: [],
  compatibility: ['SOURCE_RASTER', 'PREPARED_RASTER'].map(type => ({ source: type, target: type, compatible: true })),
}
const image = { analyses: ['NDVI', 'NDWI'] as Analysis[] }

function model({ nodes, wires }: Pick<Guided, 'nodes' | 'wires'>) {
  return guidedGraph(nodes, wires, catalogue)!
}

function draft(...operations: Analysis[]) {
  const contracts = guidedContracts(catalogue)!
  const ingest = createNode(contracts.ingest, 1)
  const prepare = createNode(contracts.prepare, 2)
  ingest.data.inputs.upload = 'image'
  let state = model(reconnect(model({ nodes: [ingest, prepare], wires: [] })))
  for (const op of operations) state = model(toggleIndex(state, op))
  return state
}

it.each([['NDVI'], ['NDWI'], ['NDVI', 'NDWI']] as Analysis[][])('round trips coordinate-free indices starting with %s', (...ops) => {
  const state = draft(...ops)
  const definition = { id: 'test', name: 'Test', revision: 1, parameters: {}, ...graph(state.nodes, state.wires) }
  expect(definition.results.map(r => r.name)).toEqual(ops.map(op => op.toLowerCase()))
  expect(definition.edges.slice(1).every(e => e.source.stageId === state.prepare.id)).toBe(true)
  expect(JSON.stringify(definition)).not.toMatch(/longitude|latitude|spectral-profile|result-join/)
  const restored = model(restore(definition, templates(catalogue)))
  expect(sameDefinition(definition, { ...definition, ...graph(restored.nodes, restored.wires) })).toBe(true)
  expect(analysisState(restored, image).runnable).toBe(true)
})

it('keeps file changes separate from choices and suppresses unavailable outputs', () => {
  const both = draft('NDVI', 'NDWI')
  expect(analysisState(both, { analyses: ['NDVI'] })).toMatchObject({ outputs: ['NDVI'], runnable: false })
  expect(analysisState(both, { analyses: [] })).toMatchObject({ outputs: [], available: [], runnable: false })
  expect(analysisState(both).runnable).toBe(false)
  expect(analysisState(both, image).outputs).toEqual(image.analyses)
  expect(analysisState(draft(), image).runnable).toBe(false)
})

it('repairs only the explicitly selected branch regardless of names, order and positions', () => {
  const both = draft('NDVI', 'NDWI')
  const water = both.branches.NDWI!.node
  water.data.results.result = 'custom'
  water.position = both.ingest.position
  const broken = model({ nodes: both.nodes.toReversed(), wires: both.wires.filter(w => w.target !== water.id) })
  expect(analysisState(broken, image)).toMatchObject({ outputs: ['NDVI'], runnable: false })
  const html = renderToStaticMarkup(<GuidedWorkflow model={broken} choose={() => {}} replace={() => {}}
    source={{ loading: false, retry: () => {} }} />)
  expect(html).toContain('Connect prepared image')
  const fixed = model(reconnect(broken, 'NDWI'))
  expect(fixed.wires.at(-1)).toMatchObject({ source: both.prepare.id, target: water.id })
  expect(fixed.branches.NDWI?.alias).toBe('custom')
  expect(analysisState(fixed, image).runnable).toBe(true)
  expect(broken.wires).toHaveLength(2)
  expect(reconnect(fixed, 'NDVI').wires).toBe(fixed.wires)
  const missing = model({ nodes: fixed.nodes, wires: fixed.wires.slice(1) })
  expect(analysisState(missing, image).outputs).toEqual([])
  expect(analysisState(model(reconnect(missing)), image).runnable).toBe(true)
})

it('allocates stable names across collisions and leaves unrelated stages intact', () => {
  const base = draft('NDVI')
  base.ingest.data.inputs.upload = 'ndwi'
  base.ingest.id = 'ndwi'
  base.wires[0].source = 'ndwi'
  base.wires[0].id = 'to-ndwi'
  const added = model(toggleIndex(base, 'NDWI'))
  expect(added.branches.NDWI?.node.id).toBe('ndwi-2')
  expect(added.branches.NDWI?.alias).toBe('ndwi-2')
  expect(added.wires.at(-1)?.id).toBe('to-ndwi-2')
  const removed = model(toggleIndex(added, 'NDWI'))
  expect(removed.nodes).toEqual(base.nodes)
  expect(removed.wires).toEqual(base.wires)
  expect(toggleIndex(removed, 'NDWI').nodes).toEqual(added.nodes)
})

it('refuses ambiguous, custom or incompatible graphs without dropping anything', () => {
  const state = draft('NDVI')
  expect(guidedContracts({ ...catalogue, compatibility: [] })).toBeUndefined()
  expect(guidedContracts({ ...catalogue, plugins: [] })).toBeUndefined()
  const changed = structuredClone(catalogue)
  changed.plugins[1].ports[0].type = 'SOURCE_RASTER'
  expect(guidedGraph(state.nodes, state.wires, changed)).toBeUndefined()
  const extra = { ...state.prepare, id: 'other' }
  expect(model({ ...state, nodes: [...state.nodes, extra] })).toBeUndefined()
  expect(model({ ...state, wires: [...state.wires, { ...state.wires[1], id: 'extra' }] })).toBeUndefined()
  state.nodes[2].data.results.result = 'first, second'
  expect(model(state)).toBeUndefined()
  expect(state.nodes[2].data.results.result).toBe('first, second')
})

it('explores a ready source without band math and round trips its only terminal output', () => {
  const both = draft('NDVI', 'NDWI')
  const explore = model(toggleExplore(both))
  const definition = { id: 'test', name: 'Test', revision: 1, parameters: {}, ...graph(explore.nodes, explore.wires) }
  expect(definition.results).toEqual([{ name: 'image-preview', type: 'PREPARED_RASTER',
    source: { stageId: both.prepare.id, portName: 'preparedRaster' } }])
  expect(definition.stages).toHaveLength(2)
  expect(definition.edges).toHaveLength(1)
  const withoutMath = { ...catalogue, plugins: catalogue.plugins.slice(0, 1) }
  const restored = restore(definition, templates(withoutMath))
  const state = guidedGraph(restored.nodes, restored.wires, withoutMath)!
  expect(analysisState(state, { analyses: [] })).toMatchObject({ prepared: true, runnable: true, outputs: [] })
  expect(analysisState(state).runnable).toBe(false)
  expect(analysisState(model(toggleExplore(explore)), image).runnable).toBe(false)
  expect(analysisState(both, image).outputs).toEqual(image.analyses)
})

it('never runs disconnected exploration or drops extra prepared aliases', () => {
  const explore = model(toggleExplore(draft()))
  const broken = model({ ...explore, wires: [] })
  expect(analysisState(broken, image).runnable).toBe(false)
  expect(analysisState(model(reconnect(broken)), image).runnable).toBe(true)
  explore.prepare.data.results.preparedRaster = 'one, two'
  expect(model(explore)).toBeUndefined()
})

it('adds catalogue operations and leaves a detached child waiting for an input', () => {
  const extended = structuredClone(catalogue)
  extended.compatibility.push({ source: 'DERIVED_RASTER', target: 'DERIVED_RASTER', compatible: true })
  extended.plugins.push({ ...plugin, category: 'ANALYSIS_TOOL', id: 'scale', parameterSchema: {},
    ports: ports('in', 'DERIVED_RASTER', 'out', 'DERIVED_RASTER'),
    operations: [{ operationId: 'scale', label: 'Scale', basic: true, preset: {}, requiredBands: [],
      inputPort: 'in', outputPort: 'out', displayType: 'RASTER' }] })
  const base = draft('NDWI')
  const added = toggleIndex(guidedGraph(base.nodes,base.wires,extended)!, 'scale/scale')
  const full = guidedGraph(added.nodes,added.wires,extended)!
  expect(full.branches['scale/scale'].missing).toBe(false)
  const removed = toggleIndex(full, 'NDWI')
  expect(guidedGraph(removed.nodes, removed.wires, extended)?.branches['scale/scale'].missing).toBe(true)
})

it.each(['sentinel2-l2a', 'landsat-c2-l2'])('recognizes %s only with its complete versioned rectangle', reader => {
  const area = { epsg: 32635, west: 467320, east: 469320, south: 4240420, north: 4242420 }
  const product: Catalogue = { ...catalogue, plugins: [...catalogue.plugins, {
    ...plugin, id: reader, category: 'DATA_INGESTOR',
    parameterSchema: Object.fromEntries(Object.keys(area).map(key => [key, {
      type: 'INTEGER', defaultValue: null, required: true, allowedValues: [], minimum: null, maximum: null,
    }])),
    ports: ports('upload', 'UPLOADED_PRODUCT', 'sourceRaster', 'SOURCE_RASTER'),
  }] }
  const { nodes, wires, ingest } = draft('NDVI')
  ingest.data.template = guidedContracts(product, reader)!.ingest
  ingest.data.parameters = area
  const restored = guidedGraph(nodes, wires, product)!
  expect(graph(restored.nodes, restored.wires).inputs[0].type).toBe('UPLOADED_PRODUCT')
  expect(restored.ingest.data.parameters).toEqual(area)
  ingest.data.parameters = { ...area, extra: 1 }
  expect(guidedGraph(nodes, wires, product)).toBeUndefined()
})

import { mixedGrids, readerAreas } from './validation'

it.each(['sentinel2-l2a', 'landsat-c2-l2'])('round trips all four indices and every removal on %s', reader => {
  const area = { epsg: 32635, west: 465320, east: 471320, south: 4238420, north: 4244420 }
  const product = structuredClone(catalogue)
  product.plugins.push({ ...plugin, id: reader, category: 'DATA_INGESTOR',
    parameterSchema: Object.fromEntries(Object.keys(area).map(key => [key, {
      type: 'INTEGER', defaultValue: null, required: true, allowedValues: [], minimum: null, maximum: null,
    }])), ports: ports('upload', 'UPLOADED_PRODUCT', 'sourceRaster', 'SOURCE_RASTER') })
  const names = ['NBR', 'NDMI', 'NDWI', 'NDVI']
  const supportedOperations = names.map(op => 'band-math/' + op)
  product.plugins[1].operations = names.map(operationId => ({
    operationId, label: operationId, preset: { operation: operationId }, basic: true,
    requiredBands: [], inputPort: 'raster', outputPort: 'result', displayType: 'INDEX',
  }))
  const start = draft()
  start.ingest.data.template = guidedContracts(product, reader)!.ingest
  start.ingest.data.parameters = area
  let state = guidedGraph(start.nodes, start.wires, product)!
  const sentinel = reader === 'sentinel2-l2a'
  for (const op of [...names, ...names.toReversed()]) {
    const changed = toggleIndex(state, op)
    const doc = { id: 'p7', name: 'P7', revision: 1, parameters: {}, ...graph(changed.nodes, changed.wires) }
    const restored = restore(doc, templates(product))
    state = guidedGraph(restored.nodes, restored.wires, product)!
    expect(state).toBeDefined()
    const size = doc.results.length
    expect(doc.inputs).toHaveLength(sentinel && size > 2 ? 2 : 1)
    expect(analysisState(state, { ...image, supportedOperations }).runnable).toBe(size > 0)
    if (size !== 4) continue
    const paths = readerAreas({ ...doc, stages: doc.stages.toReversed(), edges: doc.edges.toReversed() }, false)
    expect(paths.get(state.ingest.id)?.analyses.sort()).toEqual(sentinel ?
      ['band-math/NDVI', 'band-math/NDWI'] : supportedOperations.toSorted())
    if (state.coarse) expect(paths.get(state.coarse.ingest.id)?.analyses.sort()).toEqual(['band-math/NBR', 'band-math/NDMI'])
    expect(state.coarse?.ingest.data.parameters).toEqual(sentinel ? area : undefined)
    const nbr = state.wires.find(w => w.target === 'nbr')!
    expect(nbr.source).toBe(state.coarse?.prepare.id ?? state.prepare.id)
    expect(state.wires.find(w => w.target === 'ndvi')?.source).toBe(state.prepare.id)
    const wrong = state.wires.map(w => w === nbr ? { ...w, source: state.prepare.id } : w)
    const byId = new Map(state.nodes.map(n => [n.id, n]))
    expect(mixedGrids(byId, wrong).has(nbr.id)).toBe(sentinel)
    if (sentinel) {
      expect(guidedGraph(state.nodes, wrong, product)).toBeUndefined()
      // Advanced can create the reader and preparation stages in any order.
      for (const order of [state.nodes.toReversed(), [state.coarse!.prepare,
        ...state.nodes.filter(n => n !== state.coarse!.prepare)]]) {
        const edited = guidedGraph(order, state.wires.toReversed(), product)!
        expect(edited.ingest).toBe(state.ingest)
        expect(edited.prepare).toBe(state.prepare)
        expect(edited.coarse).toEqual(state.coarse)
        expect(analysisState(edited, { ...image, supportedOperations }).runnable).toBe(true)
      }
      const disconnected = guidedGraph(state.nodes, state.wires.filter(w => w !== nbr), product)!
      expect(reconnect(disconnected, 'NBR').wires.at(-1)?.source).toBe(state.coarse?.prepare.id)
      const modified = structuredClone(state.nodes)
      modified.find(n => n.id === state.coarse!.ingest.id)!.data.parameters.west = 465340
      expect(guidedGraph(modified, state.wires, product)).toBeUndefined()
    }
  }
})

import { areaKey, selections } from './operations'

it('keeps a threshold on its own source through restore, editing and a change of resolution', () => {
  const cat = structuredClone(catalogue)
  const area = { epsg: 32635, west: 465320, east: 471320, south: 4238420, north: 4244420 }
  cat.compatibility.push({ source: 'DERIVED_RASTER', target: 'DERIVED_RASTER', compatible: true })
  cat.plugins.push({ ...plugin, id: 'sentinel2-l2a', category: 'DATA_INGESTOR',
    parameterSchema: Object.fromEntries(Object.keys(area).map(key => [key, {
      type: 'INTEGER', defaultValue: null, required: true, allowedValues: [], minimum: null, maximum: null,
    }])), ports: ports('upload', 'UPLOADED_PRODUCT', 'sourceRaster', 'SOURCE_RASTER') })
  cat.plugins.push({ ...plugin, id: 'threshold-area', category: 'ANALYSIS_TOOL',
    parameterSchema: { threshold: { type: 'NUMBER', defaultValue: null, required: true,
      minimum: null, maximum: null, allowedValues: [] } },
    ports: ports('index', 'DERIVED_RASTER', 'report', 'THRESHOLD_REPORT'),
    operations: [{ operationId: 'area', label: 'Threshold area', basic: true, preset: {}, requiredBands: [],
      inputPort: 'index', outputPort: 'report', displayType: 'REPORT' }] })
  cat.plugins[1].operations = ['NDVI', 'NBR'].map(operationId => ({
    operationId, label: operationId, preset: { operation: operationId }, basic: true,
    requiredBands: [], inputPort: 'raster', outputPort: 'result', displayType: 'INDEX',
  }))
  const supportedOperations = ['band-math/NDVI', 'band-math/NBR', areaKey]
  const newProject = (parent?: string, threshold?: number) =>
    selections(cat, supportedOperations, parent ? { [areaKey]: parent } : {}, threshold)
  expect(newProject(undefined, .3)).toHaveLength(2)
  expect(newProject('band-math/NBR')).toHaveLength(2)
  expect(newProject('band-math/NBR', 0).at(-1)).toMatchObject({
    inputOperation: 'band-math/NBR', inputPort: 'result', settings: { threshold: 0 },
  })
  const product = { ...image, supportedOperations }
  function read({ nodes, wires }: Pick<Guided, 'nodes' | 'wires'>) {
    return guidedGraph(nodes, wires, cat)!
  }
  const initial = draft()
  initial.ingest.data.template = guidedContracts(cat, 'sentinel2-l2a')!.ingest
  initial.ingest.data.parameters = area
  let state = read(toggleIndex(read(initial), 'NBR'))
  state = read(toggleIndex(state, areaKey))
  expect(state.coarse).toBeUndefined()
  expect(state.wires.find(w => w.target === 'area')?.source).toBe('nbr')
  expect(analysisState(state, product).runnable).toBe(false)
  state.branches[areaKey].node.data.parameters = { threshold: -.125 }
  state = read(toggleIndex(state, 'NDVI'))
  expect(state.coarse).toBeDefined()
  state = read(reconnect(state, areaKey, 'band-math/NDVI'))
  const doc = { id: 'p8', name: 'P8', revision: 1, parameters: {}, ...graph(state.nodes, state.wires) }
  state = read(restore(doc, templates(cat)))
  expect(state.branches[areaKey].node.data.parameters.threshold).toBe(-.125)
  expect(state.wires.find(w => w.target === 'area')?.source).toBe('ndvi')
  expect(analysisState(state, product).runnable).toBe(true)
  state = read(toggleIndex(state, 'NDVI'))
  expect(state.coarse).toBeUndefined()
  expect(state.branches[areaKey].missing).toBe(true)
  expect(analysisState(state, product).runnable).toBe(false)
  state.branches[areaKey].node.data.parameters.future = 'preserve'
  expect(read(state)).toBeUndefined()
  expect(graph(state.nodes, state.wires).stages.find(s => s.id === 'area')?.parameters.future).toBe('preserve')
})

import { datedGraph, expandDates } from './dates'

it.each(['sentinel2-l2a', 'landsat-c2-l2'])('mirrors both dates on %s and never repairs custom changes implicitly', reader => {
  const cat = structuredClone(catalogue)
  const area = { epsg: 32635, west: 465320, south: 4238420, east: 471320, north: 4244420 }
  cat.compatibility.push({ source: 'DERIVED_RASTER', target: 'DERIVED_RASTER', compatible: true })
  cat.plugins.push({ ...plugin, id: reader, category: 'DATA_INGESTOR',
    parameterSchema: Object.fromEntries(Object.keys(area).map(key => [key, {
      type: 'INTEGER', defaultValue: null, required: true, allowedValues: [], minimum: null, maximum: null,
    }])), ports: ports('upload', 'UPLOADED_PRODUCT', 'sourceRaster', 'SOURCE_RASTER') })
  cat.plugins.push({ ...plugin, id: 'index-change', category: 'ANALYSIS_TOOL', parameterSchema: {},
    ports: [...ports('after', 'DERIVED_RASTER', 'difference', 'DERIVED_RASTER'),
      { name: 'before', type: 'DERIVED_RASTER', required: true, direction: 'INPUT' }] })
  const names = ['NDVI', 'NDWI', 'NDMI', 'NBR']
  cat.plugins[1].operations = names.map(operationId => ({
    operationId, label: operationId, preset: { operation: operationId }, basic: true,
    requiredBands: [], inputPort: 'raster', outputPort: 'result', displayType: 'INDEX',
  }))
  const initial = draft()
  initial.ingest.id = 'ingest'
  initial.prepare.id = 'prepare'
  initial.wires[0] = { ...initial.wires[0], source: 'ingest', target: 'prepare' }
  initial.ingest.data.template = guidedContracts(cat, reader)!.ingest
  initial.ingest.data.parameters = area
  let model = guidedGraph(initial.nodes, initial.wires, cat)!
  let previous = expandDates(model, cat, { nodes: [], wires: [] })
  for (const op of [...names, ...names.toReversed()]) {
    const next = expandDates(toggleIndex(model, op), cat, previous)
    const doc = { id: 'p10', name: 'P10', revision: 1, parameters: {}, ...graph(next.nodes, next.wires) }
    const restored = restore(doc, templates(cat))
    model = datedGraph(restored.nodes, restored.wires, cat)!
    expect(model).toBeDefined()
    const count = Object.keys(model.branches).length
    expect(doc.results).toHaveLength(count * 3)
    expect(doc.inputs).toHaveLength(reader === 'sentinel2-l2a' && count > 2 ? 4 : 2)
    expect(doc.inputs.map(i => i.name)).toEqual(expect.arrayContaining(['before', 'after']))
    const shared = readerAreas(doc, true)
    for (const input of doc.inputs) {
      const plan = shared.get(input.target.stageId)!
      expect(plan.reference).toBe('ingest-before')
      expect(plan.later).toBe('ingest-after')
      expect(plan.analyses.toSorted()).toEqual(names.slice(0, count).map(op => 'band-math/' + op).sort())
    }
    if (count) {
      expect(readerAreas(doc, false).get('ingest-after')).toMatchObject({
        reference: 'ingest-before', later: 'ingest-after',
      })
      const bad = restored.wires.map(w => w.targetHandle === 'after' ? { ...w, source: 'ndvi-before' } : w)
      expect(datedGraph(restored.nodes, bad, cat)).toBeUndefined()
    }
    previous = next
  }
})
