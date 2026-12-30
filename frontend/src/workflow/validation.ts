import { shortwave } from './region'
import { compatible } from './guidance'
import type { Compatibility } from '../api/platform'
import type { Definition, Issue } from '../api/pipelines'
import { resultNames, type StageNode, type Wire } from './graph'

type Endpoints = Pick<Wire, 'source' | 'target' | 'sourceHandle' | 'targetHandle'>

export function incompatible(wire: Endpoints, nodes: ReadonlyMap<string, StageNode>, rules: Compatibility[]) {
  const source = nodes.get(wire.source)?.data.template.ports
    .find(port => port.direction === 'OUTPUT' && port.name === wire.sourceHandle)
  const target = nodes.get(wire.target)?.data.template.ports
    .find(port => port.direction === 'INPUT' && port.name === wire.targetHandle)
  if (!source || !target) return 'Unknown endpoint'
  const from = nodes.get(wire.source)?.data.template.id
  const to = nodes.get(wire.target)?.data.template.id
  if (to === 'index-change' && from !== 'band-math') return 'Index change requires two Band math results.'
  if (to === 'result-join' && from === 'index-change') return 'Connect the original index to Result bundle.'
  if (!compatible(source, target, rules)) {
    return `Cannot connect ${source.type} to ${target.type}`
  }
}

// A reader can supply several preparation stages, but still emits just one native grid.
export function mixedGrids(nodes: ReadonlyMap<string, StageNode>, wires: Wire[]) {
  const reader = new Map(wires.filter(w => nodes.get(w.source)?.data.template.id === 'sentinel2-l2a')
    .map(w => [w.target, w.source]))
  const grids = new Map<string, Set<number>>()
  for (const wire of wires) {
    const id = reader.get(wire.source)
    const target = nodes.get(wire.target)?.data
    if (!id || target?.template.id !== 'band-math' || !target.parameters.operation) continue
    const sizes = grids.get(id) ?? new Set<number>()
    sizes.add(shortwave('band-math/' + target.parameters.operation) ? 20 : 10)
    grids.set(id, sizes)
  }
  return new Set(wires.filter(w => (grids.get(reader.get(w.source) ?? '')?.size ?? 0) > 1
    && nodes.get(w.target)?.data.template.id === 'band-math').map(w => w.id))
}

type ReaderArea = { reference: string, later?: string, analyses: string[] }

// Follow the connected ports, not stage order, result aliases or upload IDs.
// Custom readers keep independent edits. Mirrored date pairs apply one area
// to every reader and therefore need the union of their native resolutions.
export function readerAreas(graph: Pick<Definition, 'stages' | 'edges' | 'inputs'>, mirrored: boolean) {
  const readers = new Map<string, ReaderArea>()
  for (const input of graph.inputs) {
    if (input.type !== 'UPLOADED_PRODUCT') continue
    const id = input.target.stageId
    readers.set(id, { reference: id, analyses: [] })
  }
  if (!readers.size) return readers
  const upstream = new Map<string, Map<string, string>>()
  for (const { target, source } of graph.edges) {
    const ports = upstream.get(target.stageId) ?? new Map<string, string>()
    ports.set(target.portName, source.stageId)
    upstream.set(target.stageId, ports)
  }
  const preparation = new Set(graph.stages.filter(s => s.reference.id.value === 'raster.prepare').map(s => s.id))
  const indexReader = new Map<string, string>()
  for (const stage of graph.stages) {
    if (stage.reference.id.value !== 'band-math' || !stage.parameters.operation) continue
    const prepare = upstream.get(stage.id)?.get('raster')
    const reader = prepare && preparation.has(prepare) && upstream.get(prepare)?.get('sourceRaster')
    if (!reader || !readers.has(reader)) continue
    readers.get(reader)!.analyses.push('band-math/' + stage.parameters.operation)
    indexReader.set(stage.id, reader)
  }
  if (mirrored) {
    const analyses = [...new Set([...readers.values()].flatMap(r => r.analyses))]
    for (const id of readers.keys()) readers.set(id, { reference: 'ingest-before', later: 'ingest-after', analyses })
  } else {
    // The server aligns even a custom change graph on its before input.
    for (const stage of graph.stages) {
      if (stage.reference.id.value !== 'index-change') continue
      const ports = upstream.get(stage.id)
      const reference = indexReader.get(ports?.get('before') ?? '')
      const later = indexReader.get(ports?.get('after') ?? '')
      if (!reference || !later) continue
      for (const id of [reference, later]) readers.set(id, { ...readers.get(id)!, reference, later })
    }
  }
  return readers
}

export type IssueTarget = { stage: string, field?: string }

export function mapIssues(issues: Issue[], nodes: StageNode[], wires: Wire[]) {
  const targets = new Map<string, IssueTarget>()
  const fields = new Map<string, string[]>()
  const stages = new Set<string>()
  const edges = new Set<string>()
  function mark(key: string, message: string) {
    fields.set(key, [...(fields.get(key) ?? []), message])
  }
  function port(location: string, id: string, name: string, message: string) {
    targets.set(location, { stage: id, field: `ports/${id}/${name}` })
    stages.add(id)
    mark(`ports/${id}/${name}`, message)
  }
  for (const { location, message } of issues) {
    const [group, id, field, name] = location.split('/').map(part =>
      part.replaceAll('~1', '/').replaceAll('~0', '~'))
    // "results" is a graph issue, "results/" identifies an empty alias.
    if (id === undefined) {
      mark(group, message)
    } else if (group === 'stages') {
      stages.add(id)
      const key = field ? `${field}/${id}/${name}` : `stages/${id}`
      if (nodes.some(node => node.id === id)) targets.set(location, { stage: id, field: key })
      mark(key, message)
    } else if (group === 'edges') {
      edges.add(id)
      const wire = wires.find(item => item.id === id)
      if (!wire) continue
      if (field !== 'target') port(location, wire.source, wire.sourceHandle, message)
      if (field !== 'source') port(location, wire.target, wire.targetHandle, message)
    } else if (group === 'inputs' || group === 'results') {
      for (const node of nodes) {
        for (const [key, value] of Object.entries(node.data[group])) {
          if (!value) continue
          const matches = group === 'results' ? resultNames(value).includes(id) : value === id
          if (matches) port(location, node.id, key, message)
        }
      }
    }
  }
  return { fields, stages, edges, targets }
}
