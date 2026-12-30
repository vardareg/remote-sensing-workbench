import { areaKey, operations } from './operations'
import { useEffect, useRef, useState } from 'react'
import { StageIcon } from './StageIcon'
import { StageList } from './StageList'
import type { WorkflowGraph } from './useWorkflowGraph'

export function StageLibrary({ state }: { state: WorkflowGraph }) {
  const { expanded, setExpanded, choices, add, nodes, wires, navigate, catalogue } = state
  // The report operation already exposes the entire plugin with a unique result name.
  // A matching display label on another plugin must never hide a stage.
  const presets = operations(catalogue)
  const report = presets.find(op => op.key === areaKey)
  const [overview, setOverview] = useState(false)
  const rootRef = useRef<HTMLDivElement>(null)
  const addBtnRef = useRef<HTMLButtonElement>(null)
  const stepsBtnRef = useRef<HTMLButtonElement>(null)

  useEffect(() => {
    if (!expanded && !overview) return
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        if (expanded) { setExpanded(false); addBtnRef.current?.focus() }
        if (overview) { setOverview(false); stepsBtnRef.current?.focus() }
      }
    }
    const onPointer = (event: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(event.target as Node)) {
        setExpanded(false)
        setOverview(false)
      }
    }
    window.addEventListener('keydown', onKey)
    window.addEventListener('mousedown', onPointer)
    return () => {
      window.removeEventListener('keydown', onKey)
      window.removeEventListener('mousedown', onPointer)
    }
  }, [expanded, overview, setExpanded])

  return (
    <div className="palette-float" ref={rootRef}>
      <div className="palette-triggers">
        <button ref={addBtnRef} type="button" className="palette-trigger" aria-expanded={expanded} aria-controls="stages"
          onClick={() => {
            setExpanded(!expanded)
            setOverview(false)
          }}>
          <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" aria-hidden="true">
            <path d="M12 5v14M5 12h14" />
          </svg>
          Add stage
        </button>
        {!!nodes.length && (
          <button ref={stepsBtnRef} type="button" className="palette-trigger" aria-expanded={overview} aria-controls="steps-drawer"
            onClick={() => {
              setOverview(!overview)
              setExpanded(false)
            }}>
            Steps ({nodes.length})
          </button>
        )}
      </div>
      {expanded && (
        <div id="stages" className="palette-drawer" role="group" aria-label="Add workflow stage">
          {choices.filter(template => template.kind !== 'plugin' || template.id !== report?.plugin.id).map(template => (
            <button type="button" key={template.kind + template.id}
              title={catalogue.plugins.find(p => p.id === template.id)?.description ?? template.id}
              onClick={event => {
                add(template, event.detail === 0)
                setExpanded(false)
              }}>
              <StageIcon template={template} />{template.label}
            </button>
          ))}
          {presets.map(op => <button type="button" key={op.key} disabled={!!state.operationReasons?.[op.key]}
            onClick={event => {
              add({ ...op.plugin, kind: 'plugin', label: op.plugin.displayName }, event.detail === 0, undefined, op)
              setExpanded(false)
            }}>{op.label}{state.operationReasons?.[op.key] && <small>{state.operationReasons[op.key]}</small>}</button>)}
        </div>
      )}
      {!!nodes.length && overview && (
        <div id="steps-drawer" className="palette-drawer" aria-label="Workflow steps">
          <StageList nodes={nodes} wires={wires} select={stage => {
            setOverview(false)
            navigate({ stage })
          }} />
        </div>
      )}
    </div>
  )
}
