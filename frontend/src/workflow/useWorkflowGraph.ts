import type { Definition } from '../api/pipelines'
import type { Choice } from './operations'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useEdgesState, useNodesState } from '@xyflow/react'
import type { InputBinding } from '../api/drafts'
import { productByUpload } from '../api/library'
import { getCatalogue, type Catalogue } from '../api/platform'
import { bundleIndex, compatible } from './guidance'
import { connect, createNode, freePosition, templates, type StageData, type StageNode, type Template, type Wire } from './graph'
import { restore } from './revision'
import { usePipeline } from './usePipeline'
import { useSources } from './useSources'
import { incompatible, mixedGrids, mapIssues, type IssueTarget } from './validation'

export type ProjectGraph = {
  guided: boolean
  bindings: InputBinding[]
  initial: Definition
  nodes: StageNode[]
  wires: Wire[]
}

export function useWorkflowGraph(initialCatalogue: Catalogue, project: ProjectGraph) {
  const [updated, setCatalogue] = useState<Catalogue>()
  const catalogue = updated ?? initialCatalogue
  const [catalogueError, fail] = useState('')
  const [expanded, setExpanded] = useState(false)
  const [nodes, setNodes, onNodesChange] = useNodesState<StageNode>(project.nodes)
  const [wires, setWires, onEdgesChange] = useEdgesState<Wire>(project.wires)
  const [target, setTarget] = useState<IssueTarget>()
  const [needsFit, setNeedsFit] = useState(true)
  const canvas = useRef<HTMLDivElement>(null)
  const keyboardAdd = useRef(false)
  const inspector = useRef<HTMLElement>(null)
  const sequence = useRef(0)
  const edgeSequence = useRef(0)
  const selection = nodes.filter(node => node.selected)
  const selected = selection.length === 1 ? selection[0] : undefined
  const choices = useMemo(() => templates(catalogue), [catalogue])
  const pipeline = usePipeline(project.initial, nodes, wires)
  const readers = new Set(pipeline.definition.inputs.filter(input => input.type === 'UPLOADED_PRODUCT')
    .map(input => input.target.stageId))
  const uploads = new Set(project.bindings.filter(b => readers.has(b.stageId) && b.portName === 'upload').map(b => b.artifactId))
  const productSource = useSources([...uploads], productByUpload)
  const operationReasons = !project.guided && uploads.size === 1
    ? productSource(uploads.values().next().value).image?.operationReasons : undefined
  const report = pipeline.feedback?.issues
  const issues = useMemo(() => mapIssues(report ?? [], nodes, wires), [report, nodes, wires])
  const { warnings, edges } = useMemo(() => {
    const byId = new Map(nodes.map(node => [node.id, node]))
    const warnings: { wire: Wire, message: string }[] = []
    const mixed = mixedGrids(byId, wires)
    const marked = wires.map(wire => {
      const target = byId.get(wire.target)?.data
      const key = target?.template.id + '/' + target?.parameters.operation
      // Keep the wire editable and saveable, including after changing the producer's operation.
      const port = target?.template.ports.find(p => p.name === wire.targetHandle)
      const expected = target && port && bundleIndex(target.template, port)
      const actual = expected && byId.get(wire.source)?.data.parameters.operation
      const mismatch = actual && actual !== expected
        ? `Input ${port.name} expects ${expected} but received ${actual}.` : undefined
      const message = incompatible(wire, byId, catalogue.compatibility) ?? mismatch ?? operationReasons?.[key]
        ?? (mixed.has(wire.id) ? 'Use separate Sentinel-2 readers and preparations for 10 m and 20 m.' : undefined)
      if (!message && !issues.edges.has(wire.id)) return wire
      warnings.push({ wire, message: message ?? 'Rejected connection' })
      return { ...wire, style: { stroke: 'var(--err)', strokeWidth: 3 }, label: wire.id }
    })
    return { warnings, edges: warnings.length ? marked : wires }
  }, [nodes, wires, catalogue.compatibility, issues.edges, operationReasons])

  useEffect(() => {
    if (inspector.current) inspector.current.scrollTop = 0
    if (inspector.current && keyboardAdd.current) {
      keyboardAdd.current = false
      const field = inspector.current.querySelector<HTMLElement>('input:enabled, select:enabled')
      const destination = field ?? inspector.current
      destination.focus()
    } else if (inspector.current && window.matchMedia('(max-width: 800px)').matches) {
      inspector.current.focus({ preventScroll: true })
      const anchor = nodes.length === 1 ? inspector.current : inspector.current.querySelector('h3')
      anchor?.scrollIntoView({ block: 'nearest' })
    }
  }, [selected?.id])

  useEffect(() => {
    if (!target || !inspector.current) return
    const field = Array.from(inspector.current.querySelectorAll<HTMLElement>('[data-field]'))
      .find(item => item.dataset.field === target.field)
    const control = field?.querySelector<HTMLElement>('select:enabled, input:enabled') ?? inspector.current
    control.focus()
    control.scrollIntoView({ block: 'nearest' })
    setTarget(undefined)
  }, [target])

  const latest = useRef(pipeline.definition)
  useEffect(() => { latest.current = pipeline.definition }, [pipeline.definition])
  async function refresh() {
    try {
      const next = await getCatalogue()
      const restored = restore(latest.current, templates(next))
      const byId = new Map(restored.nodes.map(n => [n.id,n.data.template]))
      for (const node of nodes) {
        const template = byId.get(node.id)
        if (template && JSON.stringify(node.data.template.ports) !== JSON.stringify(template.ports)) {
          throw new Error('Ports changed for ' + node.id + '. Draft kept.')
        }
      }
      setNodes(current => current.map(n => ({ ...n, data: { ...n.data, template: byId.get(n.id) ?? n.data.template } })))
      setCatalogue(next)
      fail('')
    } catch (error) {
      fail(error instanceof Error ? error.message : 'Catalogue unavailable.')
    }
  }

  function selectStage(stage: string) {
    setNodes(current => current.map(node => ({ ...node, selected: node.id === stage })))
    setNeedsFit(true)
  }

  function navigate(issue: IssueTarget) {
    selectStage(issue.stage)
    setTarget(issue)
  }

  function add(template: Template, fromKeyboard: boolean, connection?: {
    before: boolean, port: string, other: string, operation?: string
  }, preset?: Choice) {
    keyboardAdd.current = fromKeyboard
    setExpanded(false)
    while (nodes.some(node => node.id === `stage-${sequence.current + 1}`)) sequence.current++
    const node = createNode(template, ++sequence.current)
    if (preset) {
      Object.assign(node.data.parameters,preset.preset)
      const base = preset.operationId.toLowerCase()
      const names = new Set(pipeline.definition.results.map(r => r.name))
      let alias = base
      for (let i = 2; names.has(alias); i++) alias = base + '-' + i
      node.data.results[preset.outputPort] = alias
    }
    if (connection && selected) {
      const { before, port, other, operation } = connection
      if (operation) node.data.parameters.operation = operation
      const x = selected.position.x + (before ? -320 : 320)
      node.position = freePosition(nodes, { x, y: selected.position.y })
      if (before) link(selected.id, port, node.id, other)
      else link(node.id, other, selected.id, port)
    } else {
      const source = nodes.find(candidate => candidate.data.template.ports.some(out =>
        template.ports.some(input => compatible(out, input, catalogue.compatibility))))
      node.position = freePosition(nodes, source
        ? { x: source.position.x + 290, y: source.position.y }
        : node.position)
    }
    setNodes(current => [
      ...current.map(item => ({ ...item, selected: false })),
      { ...node, selected: true },
    ])
    setNeedsFit(true)
  }

  function update(changes: Partial<StageData>) {
    setNodes(current => current.map(node => node.id === selected?.id
      ? { ...node, data: { ...node.data, ...changes } } : node))
  }

  function link(target: string, targetHandle: string, source: string, sourceHandle: string) {
    while (wires.some(wire => wire.id === `edge-${edgeSequence.current + 1}`)) edgeSequence.current++
    const wire = { id: `edge-${++edgeSequence.current}`, source, sourceHandle, target, targetHandle }
    setWires(current => connect(current, wire))
  }

  return {
    catalogue, refresh, operationReasons, productSource, catalogueError, nodes, wires, pipeline, issues, warnings, edges, choices,
    expanded, setExpanded, setNodes, setWires, setNeedsFit,
    canvas, inspector, selected, selection, selectStage, navigate, add, link, update,
    needsFit, onNodesChange, onEdgesChange,
  }
}

export type WorkflowGraph = ReturnType<typeof useWorkflowGraph>
