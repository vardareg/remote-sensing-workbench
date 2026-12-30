import { projectLink } from './navigation'
import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { currentRuns, runDetail, submitRun, type Command, type RunDetail } from '../api/runs'
import { load } from '../api/pipelines'
import { draftLabels } from '../workflow/outputLabels'
import { ApiError } from '../api/platform'
import { createRunTracker, type Tracked } from './runTracker'

export function useProjectRuns(project: string, pipelineId: string, requested?: string) {
  const [items, setItems] = useState<Tracked[]>([])
  const [selected, select] = useState<string>()
  const [lookup, setLookup] = useState<{
    project: string, id: string, attempt: number, detail?: RunDetail, error?: string
  }>()
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [attempt, setAttempt] = useState(0)
  const [submitted, setSubmitted] = useState(0)
  const [tracker] = useState(() => createRunTracker(setItems))
  const { track } = tracker
  const pending = useRef<Command | null>(null)
  const submitting = useRef(false)
  const lifetime = useRef(new AbortController())

  useLayoutEffect(() => {
    tracker.select(requested ?? selected)
  }, [tracker, requested, selected])

  useEffect(() => {
    const controller = new AbortController()
    lifetime.current = controller
    return () => {
      controller.abort()
      tracker.clear()
    }
  }, [project, tracker])

  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    currentRuns(project, signal).then(ids => {
      if (signal.aborted) return
      for (const jobId of ids.toReversed()) track({ jobId })
      select(last => last ?? ids[0])
    }).catch(cause => { if (!signal.aborted) setError(cause.message) })
    return () => controller.abort()
  }, [project, attempt, track])

  useEffect(() => {
    setLookup(undefined)
    if (!requested) return
    const controller = new AbortController()
    const { signal } = controller
    const key = { project, id: requested, attempt }
    runDetail(project, requested, signal).then(detail => {
      if (signal.aborted) return
      track({ jobId: requested })
      select(requested)
      setLookup({ ...key, detail })
    }).catch(cause => {
      if (!signal.aborted) setLookup({ ...key, error: cause instanceof ApiError && cause.status === 404
        ? 'This run is not available in this project.' : cause.message })
    })
    return () => controller.abort()
  }, [project, requested, attempt, track])

  async function submit(intentSource: string | (() => Promise<number>)) {
    if (submitting.current) return
    submitting.current = true
    setBusy(true)
    setError('')
    const { signal } = lifetime.current
    try {
      if (typeof intentSource === 'string') {
        const detail = await runDetail(project, intentSource, signal)
        signal.throwIfAborted()
        if (detail.replayBlock) throw new Error(detail.replayBlock)
        const graph = await load(pipelineId, detail.revision, signal)
        signal.throwIfAborted()
        const { display } = draftLabels(graph, detail.outputLabels ?? {})
        const analyses = detail.analyses.map(name => display.get(name) ?? name).join(', ')
        const names = Object.values(detail.inputNames).join(', ')
        if (!window.confirm(`Run version ${detail.revision} again with its original files and engine?\n${names}\n${analyses}\n${detail.provider ?? 'No engine'} ${detail.providerVersion ?? ''}`)) return
      }
      const intent = typeof intentSource === 'string'
        ? { replayOf: intentSource } : { draftVersion: await intentSource() }
      signal.throwIfAborted()
      const last = pending.current
      if (!last || !('draftVersion' in last && 'draftVersion' in intent && last.draftVersion === intent.draftVersion
        || 'replayOf' in last && 'replayOf' in intent && last.replayOf === intent.replayOf)) {
        pending.current = { requestId: crypto.randomUUID(), ...intent }
      }
      const ticket = await submitRun(project, pending.current!, signal)
      signal.throwIfAborted()
      pending.current = null
      track(ticket)
      setSubmitted(count => count + 1)
      select(ticket.jobId)
      window.location.hash = projectLink(project, 'activity', ticket.jobId)
    } catch (cause) {
      if (cause instanceof ApiError && cause.status < 500) pending.current = null
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : 'Run failed.')
    } finally {
      submitting.current = false
      if (!signal.aborted) setBusy(false)
    }
  }

  const current = lookup?.project === project && lookup.id === requested && lookup.attempt === attempt
    ? lookup : undefined
  return { items, submitted, selected: requested ?? selected, busy, error,
    checking: !!requested && !current,
    lookupError: current?.error,
    detail: current?.detail,
    clearError: () => setError(''),
    start: (flush: () => Promise<number>) => submit(flush),
    replay: (job: string) => submit(job),
    observeActivity: tracker.observeActivity,
    retry: (jobId: string) => track({ jobId }),
    refresh: () => {
      setError('')
      // Failed runs may already have dropped out of the current-runs window.
      for (const { jobId, error } of items) if (error) track({ jobId })
      setAttempt(value => value + 1)
    } }
}
