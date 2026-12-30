import type { Detail } from '../api/library'
import type { Catalogue } from '../api/platform'
import { arrange, createNode, templates, type StageNode, type Wire } from './graph'
import { guidedGraph } from './guided'

export function commonOperations(first?: Detail, second?: Detail) {
  if (!first || !second) return first
  const supportedOperations = first.supportedOperations?.filter(key => second.supportedOperations?.includes(key)
    && (key.startsWith('band-math/') || key === 'threshold-area/area'))
  return { ...first, supportedOperations, operationReasons: { ...first.operationReasons, ...second.operationReasons } }
}

export function differenceName(index: string) {
  return index === 'NBR' ? 'dNBR' : 'Δ' + index
}

type Draft = { nodes: StageNode[], wires: Wire[] }
const before = (id: string) => id.endsWith('-before')
const strip = (id: string) => id.replace(/-before$/, '')
const report = (n: StageNode) => n.data.template.id === 'threshold-area'
const math = (n: StageNode) => n.data.template.id === 'band-math'

// Basic edits one projection of the mirrored DAG. Reuse surviving identities and layout.
export function expandDates(draft: Draft, catalogue: Catalogue, existing: Draft): Draft {
  const change = templates(catalogue).find(t => t.id === 'index-change')!
  const nodes: StageNode[] = [], wires: Wire[] = []
  const reports = draft.nodes.filter(report)
  const core = draft.nodes.filter(n => !report(n))
  const toReport = (w: Wire) => reports.some(n => n.id === w.target)
  for (const role of ['before', 'after']) {
    for (const n of core) {
      const data = { ...n.data }
      if (data.inputs.upload) data.inputs = { upload: data.inputs.upload.replace(/^image/, role) }
      if (math(n)) data.results = { result: data.results.result + '-' + role }
      nodes.push({ ...n, id: n.id + '-' + role, data })
    }
    for (const w of draft.wires.filter(w => !toReport(w))) {
      wires.push({ ...w, id: w.id + '-' + role, source: w.source + '-' + role, target: w.target + '-' + role })
    }
  }
  for (const n of core.filter(math)) {
    const delta = createNode(change, nodes.length + 1)
    delta.id = n.id + '-change'
    delta.data.results.difference = n.data.results.result + '-change'
    nodes.push(delta)
    for (const role of ['before', 'after']) {
      wires.push({ id: delta.id + '-' + role, source: n.id + '-' + role, sourceHandle: 'result',
        target: delta.id, targetHandle: role })
    }
  }
  nodes.push(...reports)
  for (const w of draft.wires.filter(toReport)) wires.push({ ...w, source: w.source + '-change', sourceHandle: 'difference' })
  const layout = new Map(existing.nodes.map(n => [n.id, n.position]))
  const placed = arrange(nodes, wires)
  const next = placed.map(n => ({ ...n, position: layout.get(n.id) ?? n.position }))
  for (const n of next.filter(n => !layout.has(n.id))) {
    while (next.some(m => n !== m && Math.abs(m.position.x - n.position.x) < 260 &&
      Math.abs(m.position.y - n.position.y) < 250)) n.position.y += 280
  }
  return { nodes: next, wires: wires.map(w => {
    const original = existing.wires.find(e => e.target === w.target && e.targetHandle === w.targetHandle)
    return original ? { ...w, id: original.id } : w
  }) }
}

// A custom Advanced graph must never be silently rewritten by switching to Basic.
export function datedGraph(nodes: StageNode[], wires: Wire[], catalogue: Catalogue) {
  if (!nodes.some(n => n.id === 'ingest-before') || !catalogue.plugins.some(p => p.id === 'index-change')) return
  const projected = nodes.filter(n => before(n.id) || report(n)).map(n => {
    const data = { ...n.data }
    if (data.inputs.upload) data.inputs = { upload: data.inputs.upload.replace(/^before/, 'image') }
    if (math(n)) data.results = { result: strip(data.results.result ?? '') }
    return { ...n, id: strip(n.id), data }
  })
  const edges = wires.filter(w => before(w.target) && before(w.source))
    .map(w => ({ ...w, id: strip(w.id), source: strip(w.source), target: strip(w.target) }))
  for (const w of wires.filter(w => projected.some(n => report(n) && n.id === w.target))) {
    edges.push({ ...w, source: w.source.replace(/-change$/, ''), sourceHandle: 'result' })
  }
  const model = guidedGraph(projected, edges, catalogue)
  if (!model || model.explore || projected.some(n => !report(n) && !math(n) &&
    !['sentinel2-l2a', 'landsat-c2-l2', 'raster.prepare'].includes(n.data.template.id))) return
  const expected = expandDates(model, catalogue, { nodes, wires })
  if (nodes.length !== expected.nodes.length || wires.length !== expected.wires.length) return
  for (const n of expected.nodes) {
    const actual = nodes.find(m => m.id === n.id)?.data
    if (!actual || actual.template.id !== n.data.template.id) return
    for (const key of ['parameters', 'inputs', 'results'] as const) {
      if (JSON.stringify(Object.entries(actual[key]).sort()) !== JSON.stringify(Object.entries(n.data[key]).sort())) return
    }
  }
  if (expected.wires.some(w => !wires.some(e => w.target === e.target && w.targetHandle === e.targetHandle &&
    e.source === w.source && w.sourceHandle === e.sourceHandle))) return
  return model
}
