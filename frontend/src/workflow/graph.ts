import type { Edge, Node } from '@xyflow/react'
import type { Catalogue, Contract, Value } from '../api/platform'

export type Template = Contract & { kind: 'plugin' | 'capability', label: string }

export function templates({ plugins, capabilities }: Pick<Catalogue, 'plugins' | 'capabilities'>): Template[] {
  const choices: Template[] = [
    ...plugins.filter(plugin => plugin.category !== 'PROCESSING_ENGINE')
      .map(plugin => ({ ...plugin, label: plugin.displayName, kind: 'plugin' as const })),
    ...capabilities.map(contract => ({
      ...contract, kind: 'capability' as const,
      label: contract.id === 'raster.prepare' ? 'Prepare raster' : contract.id,
    })),
  ]
  const order = ['DATA_INGESTOR', 'PROCESSING_ENGINE', 'ANALYSIS_TOOL']
  return choices.sort((a, b) => order.indexOf(a.category) - order.indexOf(b.category))
}

export type StageData = {
  template: Template
  parameters: Record<string, Value>
  inputs: Record<string, string>
  results: Record<string, string>
}
export type StageNode = Node<StageData, 'stage'>
export type Wire = Edge & { sourceHandle: string, targetHandle: string }

export function createNode(template: Template, index: number): StageNode {
  const parameters: StageData['parameters'] = {}
  for (const [name, spec] of Object.entries(template.parameterSchema)) {
    if (spec.defaultValue != null) parameters[name] = spec.defaultValue
  }
  return {
    id: `stage-${index}`,
    type: 'stage',
    position: { x: ((index - 1) % 3) * 310, y: Math.floor((index - 1) / 3) * 260 },
    data: { template, parameters, inputs: {}, results: {} },
  }
}

export function connect(wires: Wire[], wire: Wire) {
  return [...wires.filter(item =>
    item.target !== wire.target || item.targetHandle !== wire.targetHandle,
  ), wire]
}

// Pipeline identifiers cannot contain commas. Keep the editable list as text until serialization.
export function resultNames(value: string) {
  return value.split(',').map(name => name.trim())
}

// Only the named endpoints and workflow values cross the API boundary.
export function graph(nodes: StageNode[], wires: Wire[]) {
  return {
    stages: nodes.map(({ id, data: { template, parameters } }) => ({
      id,
      category: template.category,
      reference: { kind: template.kind, id: { value: template.id } },
      parameters,
    })),
    edges: wires.map(({ id, source, sourceHandle, target, targetHandle }) => ({
      id,
      source: { stageId: source, portName: sourceHandle },
      target: { stageId: target, portName: targetHandle },
    })),
    inputs: nodes.flatMap(({ id, data }) => data.template.ports.flatMap(port =>
      port.direction === 'INPUT' && Object.hasOwn(data.inputs, port.name) && data.inputs[port.name]
        ? [{ name: data.inputs[port.name], type: port.type, target: { stageId: id, portName: port.name } }]
        : [],
    )),
    results: nodes.flatMap(({ id, data }) => data.template.ports.flatMap(port =>
      port.direction === 'OUTPUT' && Object.hasOwn(data.results, port.name) && data.results[port.name]
        ? resultNames(data.results[port.name]).map(name => ({
            name, type: port.type, source: { stageId: id, portName: port.name },
          }))
        : [],
    )),
  }
}

// React Flow creates new node objects during dragging and selection. The API graph
// depends on ordered IDs and immutable stage data, not those layout changes.
export function createGraphSelector() {
  let previous: { nodes: StageNode[], wires: Wire[], value: ReturnType<typeof graph> } | undefined
  return (nodes: StageNode[], wires: Wire[]) => {
    const last = previous
    if (last && wires === last.wires && nodes.length === last.nodes.length &&
      nodes.every((node, i) => node.id === last.nodes[i].id && node.data === last.nodes[i].data)) {
      return last.value
    }
    const value = graph(nodes, wires)
    previous = { nodes, wires, value }
    return value
  }
}

// Place each stage after its predecessors. Keep cyclic drafts editable in a final column.
export function arrange(nodes: StageNode[], wires: Wire[]) {
  const remaining = new Set(nodes.map(node => node.id))
  const positions = new Map<string, StageNode['position']>()
  let x = 0
  while (remaining.size) {
    const blocked = new Set(wires.filter(wire => remaining.has(wire.source)).map(wire => wire.target))
    const ready = nodes.filter(node => remaining.has(node.id) && !blocked.has(node.id))
    const column = ready.length ? ready : nodes.filter(node => remaining.has(node.id))
    const heights = column.map(node => (node.measured?.height ?? 240) + 36)
    let y = -heights.reduce((sum, height) => sum + height, 0) / 2
    column.forEach((node, index) => {
      positions.set(node.id, { x, y })
      remaining.delete(node.id)
      y += heights[index]
    })
    x += 320
  }
  return nodes.map(node => ({ ...node, position: positions.get(node.id)! }))
}

export function makesCycle(wires: Wire[], source: string, target: string) {
  const pending = [target]
  const seen = new Set<string>()
  while (pending.length) {
    const id = pending.pop()!
    if (id === source) return true
    if (seen.has(id)) continue
    seen.add(id)
    for (const wire of wires) if (wire.source === id) pending.push(wire.target)
  }
  return false
}

// Keep hand-positioned nodes where the analyst put them. Search only the
// destination column, using measured heights for already rendered cards.
export function freePosition(nodes: StageNode[], start: StageNode['position']) {
  const { x } = start
  let y = start.y
  for (const node of nodes) {
    if (node.position.x >= x + 214 + 36 || node.position.x + (node.measured?.width ?? 214) + 36 <= x) continue
    y = Math.max(y, node.position.y + (node.measured?.height ?? 280) + 36)
  }
  return { x, y }
}

export function duplicateStage(nodes: StageNode[], wires: Wire[], original: StageNode) {
  const names = new Set(nodes.flatMap(n => [...Object.values(n.data.inputs), ...Object.values(n.data.results).flatMap(resultNames)]))
  const edges = new Set(wires.map(w => w.id))
  function allocate(name: string, used: Set<string>) {
    const base = name.replace(/-\d+$/, '')
    let i = 2
    while (used.has(base + '-' + i)) i++
    const id = base + '-' + i
    used.add(id)
    return id
  }
  const copy = createNode(original.data.template, nodes.length + 1)
  copy.id = allocate(original.id, new Set(nodes.map(n => n.id)))
  copy.selected = true
  copy.position = freePosition(nodes, original.position)
  copy.data.parameters = { ...original.data.parameters }
  for (const [port, name] of Object.entries(original.data.inputs)) {
    if (name) copy.data.inputs[port] = allocate(name, names)
  }
  for (const [port, aliases] of Object.entries(original.data.results)) {
    if (aliases) copy.data.results[port] = resultNames(aliases).map(alias => allocate(alias,names)).join(', ')
  }
  const incoming = wires.filter(w => w.target === original.id).map(w => ({
    ...w, id: allocate(w.id, edges), target: copy.id, selected: false,
  }))
  return { copy, nodes: [...nodes.map(n => ({...n, selected: false})), copy], wires: [...wires, ...incoming] }
}
