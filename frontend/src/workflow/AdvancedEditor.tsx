import { useEffect, useMemo, useState } from 'react'
import { Background, Controls, getViewportForBounds, Panel, ReactFlow, useReactFlow } from '@xyflow/react'
import { arrange, makesCycle, type StageNode, type Wire } from './graph'
import { DragContext, nodeTypes } from './Stage'
import { incompatible } from './validation'
import { StageInspector } from './StageInspector'
import { StageLibrary } from './StageLibrary'
import type { WorkflowGraph } from './useWorkflowGraph'

export function AdvancedEditor({ state }: { state: WorkflowGraph }) {
  const { nodes, wires, canvas, selection, selected, needsFit, issues, edges, onNodesChange,
    onEdgesChange, link, setNodes, setNeedsFit } = state
  const { fitView, getNodesBounds, setViewport, deleteElements } = useReactFlow<StageNode, Wire>()

  // Let React Flow measure the new nodes and the resized canvas before fitting.
  useEffect(() => {
    const element = canvas.current
    if (!element) return
    setNeedsFit(true)
    // A settings panel changes the usable width. Expanding details must not
    // move ports under a pointer or reset a manually chosen zoom.
    let width = element.clientWidth
    const observer = new ResizeObserver(() => {
      if (element.clientWidth !== width && element.clientWidth) setNeedsFit(true)
      width = element.clientWidth
    })
    observer.observe(element)
    return () => observer.disconnect()
  }, [canvas, setNeedsFit])

  const measured = nodes.every(node => node.measured?.width && node.measured.height)
  useEffect(() => {
    if (!needsFit || !measured) return
    const frame = requestAnimationFrame(() => {
      const box = canvas.current
      if (box && box.clientWidth >= 480 && selected) {
        // Keep the selected stage readable and in view even on a tall branch.
        // The explicit Fit control still shows the complete graph.
        const width = box.clientWidth
        const height = box.clientHeight
        const view = getViewportForBounds(getNodesBounds(nodes), width, height, 0.76, 1, '36px')
        const { x, y, width: w, height: h } = getNodesBounds([selected])
        const z = view.zoom
        view.x = Math.max(24 - x * z, Math.min(view.x, width - 52 - (x + w) * z))
        view.y = Math.max(28 - y * z, Math.min(view.y, height - 64 - (y + h) * z))
        void setViewport(view)
      } else {
        void fitView({ padding: '36px', maxZoom: 1 })
      }
      setNeedsFit(false)
    })
    return () => cancelAnimationFrame(frame)
  }, [needsFit, measured, fitView, canvas, setNeedsFit, nodes, selected, getNodesBounds, setViewport])

  const [origin, setOrigin] = useState<{ nodeId: string, handleId: string, input: boolean }>()
  const byId = useMemo(() => new Map(nodes.map(node => [node.id, node])), [nodes])
  const port = origin && byId.get(origin.nodeId)?.data.template.ports.find(p =>
    p.name === origin.handleId && (p.direction === 'INPUT') === origin.input)
  return (
    <div className="editor">
      <DragContext.Provider value={origin && port && { id: origin.nodeId, port, rules: state.catalogue.compatibility }}>
        <div className="canvas" ref={canvas} onKeyDown={event => {
          if (event.defaultPrevented || event.repeat ||
            (event.key !== 'Backspace' && event.key !== 'Delete') ||
            !(event.target instanceof Element && event.target.matches('.react-flow__node.selected, .react-flow__edge.selected'))) return
          event.preventDefault()
          void deleteElements({ nodes: selection, edges: wires.filter(wire => wire.selected) })
        }}>
          <ReactFlow<StageNode, Wire> nodeTypes={nodeTypes}
            nodes={issues.stages.size ? nodes.map(node =>
              issues.stages.has(node.id) ? { ...node, className: 'invalid' } : node) : nodes}
            edges={edges}
            onNodesChange={onNodesChange} onEdgesChange={onEdgesChange}
            isValidConnection={({ source, sourceHandle, target, targetHandle }) =>
              !!sourceHandle && !!targetHandle && source !== target && !makesCycle(wires, source, target) &&
              !incompatible({ source, sourceHandle, target, targetHandle }, byId, state.catalogue.compatibility)}
            onConnectStart={(_, { nodeId, handleId, handleType }) => {
              if (nodeId && handleId) setOrigin({ nodeId, handleId, input: handleType === 'target' })
            }}
            onConnectEnd={() => setOrigin(undefined)}
            onConnect={({ source, sourceHandle, target, targetHandle }) => {
              if (sourceHandle && targetHandle) link(target, targetHandle, source, sourceHandle)
            }}
            minZoom={0.15} deleteKeyCode={null}>
            <Background gap={20} color="#c2ccc9" />
            <Panel position="top-right">
              {nodes.length > 1 && (
                <button type="button" className="arrange" onClick={() => {
                  setNodes(arrange(nodes, wires))
                  setNeedsFit(true)
                }}>Arrange</button>
              )}
            </Panel>
            <Controls showInteractive={false} />
          </ReactFlow>
          <StageLibrary state={state} />
          {!nodes.length && (
            <div className="empty">
              <h2>Start a workflow</h2>
              <p>Use Add stage to build your workflow.</p>
            </div>
          )}
        </div>
      </DragContext.Provider>
      <StageInspector state={state} />
    </div>
  )
}
