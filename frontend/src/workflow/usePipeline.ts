import { useLayoutEffect, useMemo, useRef, useState } from 'react'
import { rejectedIssues, validate, type Definition, type Issue } from '../api/pipelines'
import { createGraphSelector, type StageNode, type Wire } from './graph'

type Feedback = { message: string, issues?: Issue[], error?: boolean }

export function usePipeline(initial: Definition, nodes: StageNode[], wires: Wire[]) {
  const [feedback, setFeedback] = useState<Feedback>()
  const validation = useRef<AbortController | null>(null)
  const selectGraph = useMemo(createGraphSelector, [])
  const draft = selectGraph(nodes, wires)
  const definition = useMemo(() => ({ ...initial, ...draft }), [initial, draft])

  // A semantic edit invalidates the report, but moving a node does not.
  useLayoutEffect(() => {
    setFeedback(undefined)
    return () => validation.current?.abort()
  }, [definition])

  async function check() {
    validation.current?.abort()
    const controller = new AbortController()
    validation.current = controller
    setFeedback({ message: 'Validating…' })
    try {
      const report = await validate(definition, controller.signal)
      if (!controller.signal.aborted) {
        setFeedback({
          error: !report.valid, issues: report.issues,
          message: report.valid ? 'Workflow connections are valid.' : 'Correct the following issues and validate again.',
        })
      }
    } catch (error) {
      if (!controller.signal.aborted) {
        setFeedback({
          error: true, issues: rejectedIssues(error),
          message: error instanceof Error ? error.message : 'Request failed.',
        })
      }
    }
  }

  return { definition, feedback, check }
}
