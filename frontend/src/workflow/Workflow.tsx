import type { ReactNode } from 'react'
import { ReactFlowProvider } from '@xyflow/react'
import '@xyflow/react/dist/style.css'
import type { Catalogue } from '../api/platform'
import { AdvancedEditor } from './AdvancedEditor'
import { useWorkflowGraph, type ProjectGraph, type WorkflowGraph } from './useWorkflowGraph'
import './workflow.css'

type Props = {
  catalogue: Catalogue
  project: ProjectGraph & { toolbar: (state: WorkflowGraph) => ReactNode }
}

export function Workflow({ project, catalogue }: Props) {
  const state = useWorkflowGraph(catalogue, project)
  if (!state.choices.length) return <p role="alert">No workflow stages available.</p>

  return (
    <section className="workflow" aria-label="Workflow editor">
      {project.toolbar(state)}
      {!project.guided && (
        <ReactFlowProvider initialNodes={state.nodes} initialEdges={state.edges} initialMinZoom={0.15}>
          <AdvancedEditor state={state} />
        </ReactFlowProvider>
      )}
    </section>
  )
}
