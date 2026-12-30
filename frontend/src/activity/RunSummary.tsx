import type { Entry } from '../api/activity'
import type { Job } from '../api/jobs'
import { projectLink } from '../workspace/navigation'
import type { useProjectRuns } from '../workspace/useProjectRuns'

export type Runs = ReturnType<typeof useProjectRuns>
export type Fix = (stage: string | null, reason: string, revision: number) => void

const STATE_LABELS: Record<string, string> = {
  QUEUED: 'Queued',
  RUNNING: 'Running',
  SUCCEEDED: 'Succeeded',
  FAILED: 'Failed',
}

const PROVIDER_LABELS: Record<string, string> = {
  'mock-engine': 'Mock engine',
  'lightweight-engine': 'Lightweight engine',
}

export function RunSummary({ project, entry, runs, fix, detailsOpen = false, onDetails }: {
  project: string
  entry: Extract<Entry, { kind: 'runs' }>
  runs: Runs
  fix: Fix
  detailsOpen?: boolean
  onDetails?: (jobId: string) => void
}) {
  const live: Job | undefined = runs.items.find(item => item.jobId === entry.key)?.job
  const state = entry.state === 'FAILED' || entry.state === 'SUCCEEDED' ? entry.state : live?.state ?? entry.state
  const failed = state === 'FAILED'
  const finished = state === 'SUCCEEDED' || failed
  const reason = live?.failure?.message ?? entry.failure ?? 'Review workflow and engine settings.'
  const stage = live?.failure?.stageId ?? entry.failedStage
  const selected = entry.key === runs.selected && detailsOpen
  const providerLabel = entry.provider ? (PROVIDER_LABELS[entry.provider] ?? entry.provider) : 'No engine'

  return (
    <>
      <div className="run-info">
        <div className="run-title">
          <strong>{providerLabel}</strong><small>Revision {entry.revision} · {entry.key.slice(0,8)}</small>
          <span className={`state-pill ${state}`}>{STATE_LABELS[state] ?? state}</span>
          {entry.replayedFrom && <small>Repeat run</small>}
        </div>
        <small className="mono">{Object.values(entry.inputs).join(', ') || 'No input files'}</small>
        {failed && <p className="failure-text">{stage ? `${stage}: ` : ''}{reason}</p>}
      </div>
      <div className="event-actions">
        <button type="button" aria-pressed={selected}
          onClick={() => {
            if (onDetails) onDetails(entry.key)
            else location.hash = projectLink(project, 'activity', entry.key)
          }}>
          Details
        </button>
        {finished && (
          <a href={projectLink(project, 'results', entry.key)}>
            {failed ? 'Diagnostics' : 'Open results'}
          </a>
        )}
        {failed && (
          <button type="button" className="outline" onClick={() => fix(stage, reason, entry.revision)}>
            Fix and retry
          </button>
        )}
        {finished && (
          <button type="button" className="outline" disabled={runs.busy} onClick={() => runs.replay(entry.key)}>
            Run again
          </button>
        )}
      </div>
    </>
  )
}
