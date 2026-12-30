import { useCallback } from 'react'
import type { Job } from '../api/jobs'
import { load } from '../api/pipelines'
import { formatDateTime, formatDateTimeFull } from '../format'
import { useResource } from '../Resource'
import { lastSuccess } from '../workspace/runTracker'
import { Results } from '../results/Results'
import { outputLabel } from '../workflow/outputLabels'
import { projectLink, type ProjectRoute } from '../workspace/navigation'
import './jobs.css'

function Time({ value }: { value: string | null }) {
  if (!value) return <>—</>
  const date = new Date(value)
  if (!Number.isFinite(date.getTime())) return <>{value}</>
  const utc = date.toISOString()
  return (
    <time dateTime={value} title={`${utc} UTC`}>
      {formatDateTimeFull(value)}
    </time>
  )
}

function Progress({ value, label }: { value: number, label: string }) {
  return <span className="progress"><progress aria-label={label} value={value} max={100} /> {value}%</span>
}

export function JobDetails({ job }: { job: Job }) {
  const { pipelineId, revision } = job
  const hasBandMath = job.stages.some(stage => stage.pluginId === 'band-math')
  const read = useCallback(async (signal: AbortSignal) => {
    const labels = new Map<string, string>()
    if (hasBandMath) {
      const graph = await load(pipelineId, revision, signal)
      for (const { id, parameters } of graph.stages) {
        if (typeof parameters.operation === 'string') labels.set(id, outputLabel(id, parameters.operation))
      }
    }
    return labels
  }, [hasBandMath, pipelineId, revision])
  const { result, retry } = useResource(read)
  const labels = result.status === 'ready' ? result.data : undefined
  const stages = job.stages.toSorted((a, b) => a.planPosition - b.planPosition)
  const finished = stages.filter(stage => stage.state === 'SUCCEEDED').length
  const running = stages.filter(stage => stage.state === 'RUNNING')

  return (
    <>
      <div className="job-overview">
        <div className="job-heading">
          <h3>Revision {job.revision}</h3>
          <strong role="status" className="state-label">{job.state}</strong>
        </div>
        <p>Processing engine: {job.provider
          ? `${job.provider.pluginId} v${job.provider.pluginVersion} (${job.provider.selection})` : 'None required'}</p>
        <div className="job-progress">
          <span>{finished} of {stages.length} stages succeeded</span>
          <Progress label="Job progress" value={job.progress} />
        </div>
        {running.length > 0 && <p>Running: {running.map(stage => stage.pluginId).join(', ')}</p>}
      </div>
      <ol className="stage-progress" aria-label="Execution order">
        {stages.map(stage => <li key={stage.stageId}>
          <span aria-hidden="true">{stage.state === 'SUCCEEDED' ? '✓' : stage.planPosition + 1}</span>
          {stage.pluginId === 'band-math' ? labels?.get(stage.stageId) ?? 'Band math' :
            stage.stageId === 'ingest' ? 'Image' : stage.stageId === 'prepare' ? 'Prepare image' : stage.stageId}
          <span className="sr-only"> {stage.state}</span>
        </li>)}
      </ol>
      {result.status === 'error' && <p role="alert">Could not load operation names.{' '}
        <button type="button" className="outline" onClick={retry}>Retry operation names</button>
      </p>}
      <dl className="times">
        <div><dt>Submitted</dt><dd><Time value={job.submittedAt} /></dd></div>
        <div><dt>Started</dt><dd><Time value={job.startedAt} /></dd></div>
        <div><dt>Finished</dt><dd><Time value={job.finishedAt} /></dd></div>
        <div><dt>Updated</dt><dd><Time value={job.updatedAt} /></dd></div>
      </dl>
      {job.failure && (
        <div role="alert" className="job-failure">
          <strong>{job.failure.code}</strong>: {job.failure.message}
          <div><Time value={job.failure.occurredAt} /></div>
        </div>
      )}
      {job.state === 'SUCCEEDED' ? <details>
        <summary>Execution details</summary>
        <p>Pipeline {job.pipelineId}</p>
        <StageTable stages={stages} />
      </details> : <StageTable stages={stages} />}
    </>
  )
}

function StageTable({ stages }: { stages: Job['stages'] }) {
  return (
      <div className="stage-table">
        <table>
          <caption>Execution order (local time, hover for UTC)</caption>
          <thead><tr><th>Stage</th><th>State</th><th>Progress</th><th>Started</th><th>Finished</th><th>Updated</th></tr></thead>
          <tbody>
            {stages.map(stage => (
              <tr key={stage.stageId}>
                <th scope="row">{stage.planPosition + 1}. {stage.stageId}
                  <small>{stage.pluginId} v{stage.pluginVersion}</small>
                </th>
                <td className={stage.state}><span className="state-label">{stage.state}</span>
                  {stage.failure && <small>{stage.failure.code}: {stage.failure.message}</small>}
                  {stage.skipReason && <small>{stage.skipReason} {stage.causalStageId}</small>}
                </td>
                <td><Progress label={stage.stageId} value={stage.progress} /></td>
                <td data-time="Started"><Time value={stage.startedAt} /></td>
                <td data-time="Finished"><Time value={stage.finishedAt} /></td>
                <td data-time="Updated"><Time value={stage.updatedAt} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
  )
}

export function ProjectMonitor({ runs, route }: {
  route: ProjectRoute
  runs: ReturnType<typeof import('../workspace/useProjectRuns').useProjectRuns>
}) {
  const selected = runs.items.find(item => item.jobId === runs.selected)
  const active = runs.items.find(item => item.job?.state === 'RUNNING' || item.job?.state === 'QUEUED')
  const pending = selected?.job?.state === 'RUNNING' || selected?.job?.state === 'QUEUED'
  const progress = pending ? selected?.job : active?.job
  const previous = lastSuccess(runs.items)
  const job = pending ? previous : selected?.job

  if (runs.checking) return <p className="route-loading" role="status">Checking project run…</p>
  if (runs.lookupError) {
    return (
      <section className="sheet">
        <p role="alert">{runs.lookupError}</p>
        <div className="project-card-links">
          <button type="button" className="outline" onClick={runs.refresh}>Retry</button>
          <a href={projectLink(route.id, 'activity')}>Back to project runs</a>
        </div>
      </section>
    )
  }

  const runControls = (
    <>
      {runs.items.length > 1 && (
        <label className="result-select-label">
          <span className="sr-only">Run</span>
          <select name="projectRun" value={runs.selected ?? ''} onChange={e => {
            location.hash = projectLink(route.id, 'results', e.target.value)
          }}>
            {runs.items.map(item => (
              <option key={item.jobId} value={item.jobId}>
                {item.job
                  ? `${formatDateTime(item.job.submittedAt)}, v${item.job.revision}, ${item.job.provider?.pluginId ?? 'No engine'} (${item.job.state})`
                  : 'Loading…'}
              </option>
            ))}
          </select>
        </label>
      )}
      {job && (job.state === 'FAILED' || job.state === 'SUCCEEDED') && (
        <button type="button" className="outline" disabled={runs.busy} onClick={() => runs.replay(job.jobId)}>
          Run again
        </button>
      )}
      <button type="button" className="outline" onClick={runs.refresh}>Refresh</button>
    </>
  )

  return (
    <section id="jobs" tabIndex={-1} className="project-results-view">
      {progress && (
        <div className="status-banner">
          <strong>{job ? 'Showing saved results while another run is in progress' : 'Preparing your first results'}</strong>
          {job && <span>Showing v{job.revision} · {job.jobId.slice(0,8)}</span>}
          <Progress value={progress.progress} label="Run progress" />
          <a href={projectLink(route.id, 'activity', progress.jobId)}>View progress</a>
        </div>
      )}
      {selected?.error && (
        <p role="alert" className="status-banner error">
          {selected.error}{' '}
          <button type="button" className="outline" onClick={() => runs.retry(selected.jobId)}>Retry monitoring</button>
        </p>
      )}
      {selected?.admission && !job?.failure && (
        <p role="alert" className="status-banner error">{selected.admission.message}</p>
      )}
      {runs.error && <p role="alert" className="status-banner error">{runs.error}</p>}

      {job && (job.state === 'FAILED' || job.state === 'SUCCEEDED') ? (
        <Results key={route.id + job.jobId} project={route.id} job={job} extraActions={runControls}
          checked={runs.detail?.jobId === job.jobId ? runs.detail : undefined} />
      ) : !progress && (
        <section className="sheet">
          <div className="project-empty">
            <h2>{selected ? 'Loading run…' : 'No results yet'}</h2>
            <p>{selected ? 'Fetching job status.' : 'Run your workflow to inspect index maps and pixel spectral profiles.'}</p>
            {!selected && <a className="action" href={projectLink(route.id, 'workflow')}>Open workflow</a>}
          </div>
        </section>
      )}
    </section>
  )
}
