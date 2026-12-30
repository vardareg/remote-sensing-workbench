import { useCallback, useEffect, useRef, useState } from 'react'
import { activity, filters, type Entry, type Filter } from '../api/activity'
import { formatDateTimeFull } from '../format'
import { JobDetails } from '../jobs/JobMonitor'
import { Resource, useResource } from '../Resource'
import { projectLink } from '../workspace/navigation'
import { RestoreDialog } from './RestoreDialog'
import { RunSummary, type Fix, type Runs } from './RunSummary'
import './activity.css'

type Props = {
  editorReady: boolean
  project: string
  runs: Runs
  restore: (revision: number) => Promise<void>
  fix: Fix
}

type VersionGroup = {
  revision: number
  versionEntry?: Extract<Entry, { kind: 'versions' }>
  runs: Extract<Entry, { kind: 'runs' }>[]
}

function groupByVersion(items: Entry[]): { groups: VersionGroup[], changes: Extract<Entry, { kind: 'changes' }>[] } {
  const byRev = new Map<number, VersionGroup>()
  const order: number[] = []
  const changes: Extract<Entry, { kind: 'changes' }>[] = []
  const ensure = (revision: number) => {
    let group = byRev.get(revision)
    if (!group) {
      group = { revision, runs: [] }
      byRev.set(revision, group)
      order.push(revision)
    }
    return group
  }
  for (const entry of items) {
    if (entry.kind === 'changes') changes.push(entry)
    else if (entry.kind === 'versions') ensure(entry.revision).versionEntry = entry
    else ensure(entry.revision).runs.push(entry)
  }
  return { groups: order.map(rev => byRev.get(rev)!), changes }
}

function Timeline({ project, runs, filter, fix, restore, editorReady, showChanges, detailsOpen, onDetails }: Props & {
  filter: Filter
  showChanges: boolean
  detailsOpen: boolean
  onDetails: (jobId: string) => void
}) {
  const [pages, setPages] = useState<string[]>([])
  const [revision, setRevision] = useState<number>()
  const cursor = pages.at(-1) ?? null
  const load = useCallback((signal: AbortSignal) => activity(project, filter, cursor, signal), [project, filter, cursor])
  return (
    <>
      <Page key={cursor} load={load} project={project} runs={runs} fix={fix} filter={filter}
        showChanges={showChanges} detailsOpen={detailsOpen} onDetails={onDetails} choose={editorReady ? setRevision : undefined}
        next={value => setPages([...pages, value])} />
      {pages.length > 0 && (
        <div className="pagination-bar">
          <button type="button" className="outline" onClick={() => setPages(pages.slice(0, -1))}>Newer activity</button>
        </div>
      )}
      {revision && <RestoreDialog revision={revision} restore={restore} close={() => setRevision(undefined)} />}
    </>
  )
}

function Page({ project, runs, fix, choose, load, next, filter, showChanges, detailsOpen, onDetails }: Pick<Props, 'project' | 'runs' | 'fix'> & {
  choose?: (value: number) => void
  load: (signal: AbortSignal) => ReturnType<typeof activity>
  next: (value: string) => void
  filter: Filter
  showChanges: boolean
  detailsOpen: boolean
  onDetails: (jobId: string) => void
}) {
  const resource = useResource(load)
  const { observeActivity } = runs
  useEffect(() => {
    if (resource.result.status !== 'ready') return
    // Activity can contain a run submitted in another tab since /runs/current.
    return observeActivity(resource.result.data.items.flatMap(entry => entry.kind === 'runs'
      && (entry.state === 'QUEUED' || entry.state === 'RUNNING') ? [entry.key] : []))
  }, [resource.result, observeActivity])
  return (
    <Resource label="activity" {...resource}>
      {page => {
        if (!page.items.length) return <p>No activity in this view yet.</p>
        if (filter === 'changes') {
          return (
            <div className="version-groups">
              <div className="version-card">
                <div className="change-list">
                  {page.items.map(entry => (
                    <div className="change-row" key={entry.kind + entry.key}>
                      <time className="mono" dateTime={entry.time}>{formatDateTimeFull(entry.time)}</time>
                      <span>{entry.summary}</span>
                    </div>
                  ))}
                </div>
              </div>
              {page.nextCursor && (
                <div className="pagination-bar">
                  <button type="button" className="outline" onClick={() => next(page.nextCursor!)}>Older activity</button>
                </div>
              )}
            </div>
          )
        }

        const { groups, changes } = groupByVersion(page.items)
        return (
          <div className="version-groups">
            {groups.map(group => (
              <section key={group.revision} className="version-card" aria-label={`Version ${group.revision}`}>
                <header className="version-head">
                  <div>
                    <h3>Version {group.revision}</h3>
                    {group.versionEntry && <small>{group.versionEntry.summary}</small>}
                  </div>
                  <div className="version-head-meta">
                    {group.versionEntry && (
                      <time className="mono" dateTime={group.versionEntry.time}>
                        {formatDateTimeFull(group.versionEntry.time)}
                      </time>
                    )}
                    {choose && group.versionEntry && (
                      <button type="button" className="outline" onClick={() => choose(group.revision)}>
                        Restore draft
                      </button>
                    )}
                  </div>
                </header>
                {group.runs.length > 0 ? (
                  <div className="version-runs">
                    {group.runs.map(entry => (
                      <div className="run-row" key={entry.key}>
                        <time className="mono" dateTime={entry.time}>{formatDateTimeFull(entry.time)}</time>
                        <RunSummary entry={entry} runs={runs} project={project} fix={fix}
                          detailsOpen={detailsOpen} onDetails={onDetails} />
                      </div>
                    ))}
                  </div>
                ) : (
                  <p className="version-empty-runs">No runs recorded for this version on this page.</p>
                )}
              </section>
            ))}

            {filter === 'all' && showChanges && changes.length > 0 && (
              <section className="version-card" aria-label="Draft edits">
                <header className="version-head">
                  <h3>Draft edits ({changes.length})</h3>
                </header>
                <div className="change-list">
                  {changes.map(entry => (
                    <div className="change-row" key={entry.key}>
                      <time className="mono" dateTime={entry.time}>{formatDateTimeFull(entry.time)}</time>
                      <span>{entry.summary}</span>
                    </div>
                  ))}
                </div>
              </section>
            )}

            {page.nextCursor && (
              <div className="pagination-bar">
                <button type="button" className="outline" onClick={() => next(page.nextCursor!)}>Older activity</button>
              </div>
            )}
          </div>
        )
      }}
    </Resource>
  )
}

export function Activity(props: Props) {
  const { runs, project } = props
  const [filter, setFilter] = useState<Filter>('all')
  const [showChanges, setShowChanges] = useState(false)
  const [detailsOpen, setDetailsOpen] = useState(!!props.runs.selected)
  const [refresh, setRefresh] = useState(0)
  const detailsRef = useRef<HTMLDetailsElement>(null)
  const selected = runs.items.find(item => item.jobId === runs.selected)
  const job = selected?.job
  const active = runs.items.filter(item => item.job?.state === 'QUEUED' || item.job?.state === 'RUNNING')

  function openDetails(jobId: string) {
    if (runs.selected === jobId && detailsOpen) {
      setDetailsOpen(false)
      return
    }
    setDetailsOpen(true)
    if (runs.selected !== jobId) {
      location.hash = projectLink(project, 'activity', jobId)
    }
    requestAnimationFrame(() => {
      detailsRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
    })
  }

  return (
    <section id="jobs" className="activity-sheet" aria-label="Project activity">
      <div className="activity-header">
        <div>
          <h2>Activity</h2>
          <small>Runs grouped by workflow version for side-by-side engine comparison.</small>
        </div>
        <div className="activity-toolbar">
          {filter === 'all' && (
            <button type="button" className="outline" aria-pressed={showChanges}
              onClick={() => setShowChanges(v => !v)}>
              {showChanges ? 'Hide draft edits' : 'Show draft edits'}
            </button>
          )}
          <button type="button" className="outline" onClick={() => {
            runs.refresh()
            setRefresh(r => r + 1)
          }}>
            Refresh runs
          </button>
        </div>
      </div>

      {active.map(item => (
        <div key={item.jobId} className="status-banner">
          <strong>{item.job!.state}</strong>
          <progress max={100} value={item.job!.progress} aria-label="Run progress" />
          <span className="mono">{item.job!.progress}%</span>
          <span>Version {item.job!.revision} ({item.job!.provider?.pluginId ?? 'No engine'})</span>
          {item !== selected && <a href={projectLink(project, 'activity', item.jobId)}>View progress</a>}
        </div>
      ))}

      {!runs.checking && !runs.lookupError && job?.state === 'SUCCEEDED' && (
        <div className="status-banner run-success">
          <strong>Analysis complete</strong>
          <a className="action" href={projectLink(project, 'results', job.jobId)}>Open results</a>
        </div>
      )}

      {runs.checking ? (
        <p role="status">Checking project run…</p>
      ) : runs.lookupError ? (
        <p role="alert">{runs.lookupError} <a href={projectLink(project, 'activity')}>Back to project runs</a></p>
      ) : job && (
        <details ref={detailsRef} className="run-summary-panel" key={job.jobId}
          open={detailsOpen} onToggle={event => setDetailsOpen(event.currentTarget.open)}>
          <summary>
            Run details: Version {job.revision} (<strong className={`state-inline ${job.state}`}>{job.state}</strong>)
          </summary>
          <JobDetails job={job} />
        </details>
      )}

      {selected?.error && (
        <p role="alert">
          {selected.error}{' '}
          <button type="button" className="outline" onClick={() => runs.retry(selected.jobId)}>Retry monitoring</button>
        </p>
      )}
      {runs.error && <p role="alert">{runs.error}</p>}

      <div className="activity-filters" role="group" aria-label="Filter activity">
        {filters.map(kind => (
          <button type="button" key={kind} aria-pressed={filter === kind}
            onClick={() => setFilter(kind)}>
            {kind[0].toUpperCase() + kind.slice(1)}
          </button>
        ))}
      </div>

      {!props.editorReady && (
        <p>To restore a version, first open the draft in <a href={projectLink(project)}>Workflow</a>.</p>
      )}

      <Timeline key={[project, filter, refresh, runs.submitted].join('/')}
        filter={filter} showChanges={showChanges} detailsOpen={detailsOpen} onDetails={openDetails} {...props} />
    </section>
  )
}
