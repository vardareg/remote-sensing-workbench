import type { Detail } from '../api/library'
import type { Catalogue } from '../api/platform'
import { createNode, resultNames, templates, type StageNode, type Template, type Wire } from './graph'
import { isRegion, regionKeys, shortwave } from './region'
import { incompatible } from './validation'

import { areaKey, operations, sources, type Choice } from './operations'

function branchKey(choice: Choice) {
  return choice.plugin.id === 'band-math' ? choice.operationId : choice.key
}

function pair(template: Template | undefined, input: string, output: string) {
  return template?.ports.length === 2 && template.ports.every(port => port.required) &&
    template.ports.some(p => p.direction === 'INPUT' && p.name + '/' + p.type === input) &&
    template.ports.some(p => p.direction === 'OUTPUT' && p.name + '/' + p.type === output)
}

export function guidedContracts(catalogue: Catalogue, reader?: string) {
  const product = !!reader
  const choices = templates(catalogue)
  const ingest = choices.find(t => t.id === (reader ?? 'generic-geotiff-ingestor') && t.category === 'DATA_INGESTOR')
  const prepare = choices.find(t => t.id === 'raster.prepare' && t.kind === 'capability' && t.category === 'PROCESSING_ENGINE')
  const math = choices.find(t => t.id === 'band-math' && t.category === 'ANALYSIS_TOOL')
  if (!ingest || !prepare || !pair(ingest, product ? 'upload/UPLOADED_PRODUCT' : 'upload/UPLOADED_GEOTIFF', 'sourceRaster/SOURCE_RASTER')
    || !pair(prepare, 'sourceRaster/SOURCE_RASTER', 'preparedRaster/PREPARED_RASTER')
    || Object.keys(ingest.parameterSchema).length !== (product ? regionKeys.length + Number('fullScene' in ingest.parameterSchema)
      + Number('polygon' in ingest.parameterSchema) : 0)
    || product && ingest.parameterSchema.polygon && (ingest.parameterSchema.polygon.type !== 'STRING' || ingest.parameterSchema.polygon.required)
    || product && ingest.parameterSchema.fullScene && (ingest.parameterSchema.fullScene.type !== 'BOOLEAN' || ingest.parameterSchema.fullScene.required)
    || product && !regionKeys.every(key => ingest.parameterSchema[key]?.type === 'INTEGER' && ingest.parameterSchema[key].required)
    || Object.keys(prepare.parameterSchema).length
    || !catalogue.compatibility.some(rule => rule.source === 'SOURCE_RASTER'
      && rule.target === 'SOURCE_RASTER' && rule.compatible)) return
  const supportsIndices = math && pair(math, 'raster/PREPARED_RASTER', 'result/DERIVED_RASTER')
    && Object.keys(math.parameterSchema).length === 1 && math.parameterSchema.operation?.type === 'STRING'
    && math.parameterSchema.operation.required && catalogue.compatibility.some(rule =>
      rule.source === 'PREPARED_RASTER' && rule.target === 'PREPARED_RASTER' && rule.compatible)
  return { ingest, prepare, math: supportsIndices ? math : undefined }
}

type Draft = { nodes: StageNode[], wires: Wire[] }
export type Branch = { choice: Choice, node: StageNode, alias: string, missing: boolean }
export type Guided = Draft & {
  ingest: StageNode, prepare: StageNode, coarse?: { ingest: StageNode, prepare: StageNode }, math?: Template, explore: boolean, missingSource: boolean,
  catalogue: Catalogue, branches: Record<string, Branch>
}

const empty = (record: object) => Object.keys(record).length === 0
const matches = (node: StageNode, template: Template) =>
  node.data.template.id === template.id && node.data.template.kind === template.kind

// Recognize by contract and port identity. Never rewrite a custom graph to make it fit.
export function guidedGraph(nodes: StageNode[], wires: Wire[], catalogue: Catalogue): Guided | undefined {
  const product = nodes.find(n => n.data.template.ports.some(p => p.type === 'UPLOADED_PRODUCT'))?.data.template.id
  const contracts = guidedContracts(catalogue, product)
  if (!contracts) return
  const readers = nodes.filter(n => matches(n, contracts.ingest))
  const preparations = nodes.filter(n => matches(n, contracts.prepare))
  if (!readers.length || readers.length !== preparations.length || readers.length > 2
    || readers.some(n => !(product ? isRegion(n.data.parameters) : empty(n.data.parameters))
      || !empty(n.data.results) || Object.keys(n.data.inputs).length !== 1 || !n.data.inputs.upload?.trim())
    || preparations.some(n => !empty(n.data.parameters) || !empty(n.data.inputs))) return
  const byId = new Map(nodes.map(n => [n.id, n]))
  if (byId.size !== nodes.length || new Set(wires.map(w => w.id)).size !== wires.length) return
  const branches: Guided['branches'] = Object.create(null)
  const options = operations(catalogue).filter(o => o.basic)
  const names = new Set(readers.map(n => n.data.inputs.upload))
  for (const node of nodes) {
    if (readers.includes(node) || preparations.includes(node)) continue
    const { parameters, inputs, results } = node.data
    const candidates = options.filter(o => o.plugin.id === node.data.template.id &&
      o.plugin.ports.length === 2 && (o.key === areaKey
        ? o.output === 'THRESHOLD_REPORT' && o.input === 'DERIVED_RASTER' &&
          o.plugin.parameterSchema.threshold?.type === 'NUMBER' &&
          Object.keys(parameters).every(k => k === 'threshold' && Number.isFinite(parameters[k]))
        : Object.keys(parameters).length === Object.keys(o.preset).length &&
          Object.entries(o.preset).every(([k,v]) => parameters[k] === v)))
    const choice = candidates[0]
    if (candidates.length !== 1 || !empty(inputs) || Object.keys(results).length !== 1
      || !results[choice.outputPort] || resultNames(results[choice.outputPort]).length !== 1) return
    const op = branchKey(choice)
    if (branches[op]) return
    const alias = results[choice.outputPort].trim()
    if (!/^[a-z0-9]+(?:[._-][a-z0-9]+)*$/i.test(alias) || names.has(alias)) return
    names.add(alias)
    branches[op] = { choice, node, alias, missing: true }
  }
  // Advanced preserves creation order. Identify the 20 m path by its edges, even when
  // the two preparations and their readers were added in different orders.
  let coarse: Guided['coarse']
  if (readers.length === 2) {
    const source = new Map(wires.map(w => [w.target, w.source]))
    const direct = Object.values(branches).filter(b => b.choice.input === 'PREPARED_RASTER' && source.has(b.node.id))
    const path = (swir: boolean) => direct.find(b => shortwave(b.choice.key) === swir)
    const swir = path(true)
    const visible = path(false)
    let second: StageNode | undefined = preparations[1]
    if (swir) second = preparations.find(p => p.id === source.get(swir.node.id))
    else if (visible) second = preparations.find(p => p.id !== source.get(visible.node.id))
    if (!second) return
    const reader = readers.find(r => r.id === source.get(second.id))
    if (!reader) return
    coarse = { ingest: reader, prepare: second }
  }
  const ingest = readers.find(r => r !== coarse?.ingest)!
  const prepare = preparations.find(p => p !== coarse?.prepare)!
  if (coarse && (product !== 'sentinel2-l2a' || !empty(coarse.prepare.data.results)
    || coarse.ingest.data.inputs.upload === ingest.data.inputs.upload
    || ['polygon', 'fullScene', ...regionKeys].some(k => ingest.data.parameters[k] !== coarse.ingest.data.parameters[k]))) return
  const explore = !empty(prepare.data.results)
  if (explore && (nodes.length !== 2 || Object.keys(prepare.data.results).length !== 1
    || !prepare.data.results.preparedRaster?.trim() || resultNames(prepare.data.results.preparedRaster).length !== 1)) return
  if (product === 'sentinel2-l2a') {
    const groups = new Set(Object.values(branches).filter(b => b.choice.input === 'PREPARED_RASTER')
      .map(b => shortwave(b.choice.key)))
    if (coarse ? groups.size !== 2 : groups.size === 2) return
  }
  let missingSource = true
  let coarseConnected = false
  for (const wire of wires) {
    if (incompatible(wire, byId, catalogue.compatibility)) return
    if (wire.source === ingest.id && wire.target === prepare.id && missingSource) {
      missingSource = false
    } else if (coarse && wire.source === coarse.ingest.id && wire.target === coarse.prepare.id && !coarseConnected) {
      coarseConnected = true
    } else {
      const branch = Object.values(branches).find(b => b.node.id === wire.target)
      if (!branch?.missing || wire.targetHandle !== branch.choice.inputPort) return
      const expected = coarse && shortwave(branch.choice.key) ? coarse.prepare : prepare
      if (branch.choice.input === 'PREPARED_RASTER' ? wire.source !== expected.id :
        !Object.values(branches).some(b => b.node.id === wire.source && b.choice.outputPort === wire.sourceHandle)) return
      branch.missing = false
    }
  }
  if (coarse && !coarseConnected) return
  return { catalogue, nodes, wires, ingest, prepare, coarse, math: contracts.math, explore, missingSource, branches }
}

function unique(base: string, used: string[]) {
  const names = new Set(used)
  let id = base
  for (let i = 2; names.has(id); i++) id = base + '-' + i
  return id
}

export function reconnect(model: Guided, op?: string, parentKey?: string): Draft {
  const { nodes, wires, ingest, prepare } = model
  const branch = op ? model.branches[op] : undefined
  if (op ? !branch : !model.missingSource) return { nodes, wires }
  const parent = Object.values(model.branches).find(b => b.choice.key === parentKey)
  const input = model.coarse && branch && shortwave(branch.choice.key) ? model.coarse.prepare : prepare
  const target = branch ? branch.node : prepare
  const wire = {
    id: unique(op ? 'to-' + branch!.choice.operationId.toLowerCase() : 'source', wires.map(w => w.id)),
    source: parent?.node.id ?? (branch ? input.id : ingest.id),
    sourceHandle: parent?.choice.outputPort ?? (branch ? 'preparedRaster' : 'sourceRaster'),
    target: target.id, targetHandle: branch?.choice.inputPort ?? 'sourceRaster',
  }
  const previous = wires.find(w => w.target === target.id)
  if (previous?.source === wire.source) return { nodes, wires }
  const rest = wires.filter(w => w !== previous)
  if (branch && branch.choice.input !== 'PREPARED_RASTER' && !parent) return { nodes, wires: rest }
  return { nodes, wires: [...rest, wire] }
}

// A prepared raster is terminal only when no index consumes it.
export function toggleExplore(model: Guided): Draft {
  const { ingest, prepare, explore, nodes, wires } = model
  const results: Record<string, string> = explore ? {} : {
    preparedRaster: unique('image-preview', [ingest.data.inputs.upload]),
  }
  return {
    nodes: nodes.filter(n => n === ingest || n === prepare).map(n => n === prepare
      ? { ...n, data: { ...n.data, results } } : n),
    wires: wires.filter(w => w.target === prepare.id),
  }
}

// Basic owns the second Sentinel path only while both native resolutions are needed.
// Keep result aliases, missing connections, stage identities and edits on surviving nodes.
function resizePaths(model: Guided, choices: Choice[]): Guided {
  if (model.ingest.data.template.id !== 'sentinel2-l2a') return model
  const direct = choices.filter(o => o.input === 'PREPARED_RASTER')
  const split = direct.some(o => shortwave(o.key)) && direct.some(o => !shortwave(o.key))
  if (split === !!model.coarse) return model
  const { nodes, wires, ingest, prepare } = model
  const targets = new Set(Object.values(model.branches).filter(b => shortwave(b.choice.key)).map(b => b.node.id))
  if (model.coarse) {
    const path = model.coarse
    return { ...model, coarse: undefined, nodes: nodes.filter(n => n !== path.ingest && n !== path.prepare),
      wires: wires.filter(w => w.source !== path.ingest.id)
        .map(w => w.source === path.prepare.id ? { ...w, source: prepare.id } : w) }
  }
  const ids = nodes.map(n => n.id)
  const aliases = [ingest.data.inputs.upload, ...Object.values(model.branches).map(b => b.alias)]
  const y = Math.max(...nodes.map(n => n.position.y)) + 310
  const reader = createNode(ingest.data.template, nodes.length + 1)
  reader.id = unique('ingest-20', ids)
  reader.position = { x: ingest.position.x, y }
  reader.data.parameters = { ...ingest.data.parameters }
  reader.data.inputs.upload = unique('image-20', aliases)
  const second = createNode(prepare.data.template, nodes.length + 2)
  second.id = unique('prepare-20', ids)
  second.position = { x: prepare.position.x, y }
  const edges = wires.map(w => w.source === prepare.id && targets.has(w.target) ? { ...w, source: second.id } : w)
  edges.push({ id: unique('source-20', wires.map(w => w.id)), source: reader.id, target: second.id,
    sourceHandle: 'sourceRaster', targetHandle: 'sourceRaster' })
  return { ...model, nodes: [...nodes, reader, second], wires: edges, coarse: { ingest: reader, prepare: second } }
}

export function toggleIndex(current: Guided, key: string): Draft {
  const { branches } = current
  const choice = operations(current.catalogue).find(o => o.basic && (o.key === key || branchKey(o) === key))
  if (!choice || current.explore) return { nodes: current.nodes, wires: current.wires }
  const op = branchKey(choice)
  const existing = branches[op]
  const choices = Object.values(branches).filter(b => b !== existing).map(b => b.choice)
  if (!existing) choices.push(choice)
  const model = resizePaths(current, choices)
  const { nodes, wires } = model
  const prepare = model.coarse && shortwave(choice.key) ? model.coarse.prepare : model.prepare
  if (existing) return {
    nodes: nodes.filter(n => n !== existing.node),
    wires: wires.filter(w => w.target !== existing.node.id && w.source !== existing.node.id),
  }
  const base = choice.operationId.toLowerCase()
  const node = createNode({ ...choice.plugin, kind: 'plugin', label: choice.label }, nodes.length + 1)
  node.id = unique(base, nodes.map(n => n.id))
  const aliases = Object.values(branches).map(b => b.alias)
  const alias = unique(base, [model.ingest.data.inputs.upload, model.coarse?.ingest.data.inputs.upload ?? '', ...aliases])
  node.data.parameters = { ...choice.preset }
  node.data.results[choice.outputPort] = alias
  const x = prepare.position.x + (choice.input === 'PREPARED_RASTER' ? 320 : 640)
  let y = prepare.position.y
  while (nodes.some(n => Math.abs(n.position.x - x) < 260 && Math.abs(n.position.y - y) < 270)) y += 280
  node.position = { x, y }
  const parents = sources(model.catalogue, choice, Object.values(branches).map(b => b.choice.key))
  return reconnect({ ...model, nodes: [...nodes, node],
    branches: { ...branches, [op]: { choice, node, alias, missing: true } } }, op, choice.input !== 'PREPARED_RASTER' && parents.length === 1 ? parents[0].key : undefined)
}

export function analysisState(model: Guided, image?: Pick<Detail, 'analyses' | 'supportedOperations'>) {
  const options = operations(model.catalogue).filter(op => op.basic)
  const selected = options.map(branchKey).filter(key => model.branches[key])
  const supported = image?.supportedOperations ?? image?.analyses.map(id => 'band-math/' + id)
  const available = options.filter(op => supported?.includes(op.key)).map(branchKey)
  const outputs = selected.filter(op => available.includes(op) && !model.missingSource && !model.branches[op]?.missing
    && (op !== areaKey || Number.isFinite(model.branches[op].node.data.parameters.threshold)))
  const prepared = model.explore && !!image && !model.missingSource
  return { selected, available, outputs, prepared,
    runnable: prepared || (outputs.length > 0 && outputs.length === selected.length) }
}
