import { useCallback, useState } from 'react'
import { previewUrl } from '../api/library'
import { deleteProject, listProjects, renameProject, type ProjectSummary } from '../api/projects'
import { formatDateTime } from '../format'
import { Resource, useResource } from '../Resource'
import { projectLink } from '../workspace/navigation'

function Rename({ project, refresh }: { project: ProjectSummary, refresh: () => void }) {
  const [open, edit] = useState(false)
  const [error, fail] = useState('')
  const [busy, saving] = useState(false)
  if (!open) return <button type="button" onClick={() => edit(true)}>Rename</button>
  return <form className="rename-project" onSubmit={async event => {
    event.preventDefault()
    if (busy) return
    saving(true)
    try {
      await renameProject(project.projectId, String(new FormData(event.currentTarget).get('title')), project.projectVersion)
      refresh()
    } catch (cause) {
      fail(cause instanceof Error ? cause.message : 'Could not rename project.')
    } finally {
      saving(false)
    }
  }}>
    <input aria-label="Project name" name="title" defaultValue={project.displayName} maxLength={120} required />
    <button disabled={busy}>Save</button>
    <button disabled={busy} type="button" onClick={() => edit(false)}>Cancel</button>
    {error && <p role="alert">{error}</p>}
  </form>
}

function DeleteProject({ project, refresh }: { project: ProjectSummary, refresh: () => void }) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  async function remove() {
    if (!window.confirm(`Permanently delete “${project.displayName}”, including its draft, run history and unshared analysis files? Uploaded images stay in Data Library.`)) return
    setBusy(true)
    setError('')
    try {
      await deleteProject(project.projectId)
      refresh()
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : 'Could not delete project.')
    } finally {
      setBusy(false)
    }
  }
  return <>
    <button type="button" className="danger" disabled={busy || project.activeJobs > 0}
      onClick={() => void remove()}>{busy ? 'Deleting…' : 'Delete project'}</button>
    {error && <p role="alert">{error}</p>}
  </>
}

function Page({ query, cursor, next }: { query: string, cursor?: string, next: (value?: string) => void }) {
  const load = useCallback((signal: AbortSignal) =>
    listProjects({ q: query, limit: '12', ...(cursor ? { cursor } : {}) }, signal), [query, cursor])
  const resource = useResource(load, JSON.stringify([query, cursor]))
  return (
    <Resource label="projects" {...resource}>
      {({ items, nextCursor }) => (
        <>
          {!items.length && (
            <div className="project-empty">
              <h2>{query ? 'No matching projects' : 'Start with a satellite image'}</h2>
              <p>{query ? 'Try another project name.' : 'Upload a GeoTIFF in Data Library or create a project to compute vegetation and water indices.'}</p>
              {!query && (
                <div className="project-card-links">
                  <a className="action" href="#/projects/new">New project</a>
                  <a href="#/library">Explore Data Library</a>
                </div>
              )}
            </div>
          )}
          {items.length > 0 && (
            <div className="project-grid">
              {items.map(p => {
                const statusClass = p.activeJobs > 0 ? 'running' : p.lastSuccessfulJobId ? 'ready' : ''
                const statusText = p.activeJobs > 0
                  ? `${p.activeJobs} running`
                  : p.lastSuccessfulJobId ? 'Results ready' : 'Draft'
                return (
                  <article key={p.projectId} className="project-card">
                    <div className="project-cover">
                      <span aria-hidden="true">No preview</span>
                      {p.firstItemId ? <img loading="lazy" alt="" src={previewUrl(p.firstItemId) + '?thumbnail=true'}
                        onError={event => { event.currentTarget.hidden = true }} /> : null}
                    </div>
                    <div className="project-card-top">
                      <a className="project-card-title" href={projectLink(p.projectId)}>{p.displayName}</a>
                    </div>
                    <div className="card-draft">
                      <span>
                        {p.firstSource ?? (p.sourceCount ? 'Unnamed input' : 'No source linked')}
                        {p.sourceCount > 1 && ` +${p.sourceCount - 1}`}{p.analyses.length > 0 && ` · ${p.analyses.join(', ')}`}
                      </span>
                    </div>
                    <div className="card-state">
                      <span className={`project-status ${statusClass}`}><i aria-hidden="true" />{statusText}</span>
                      <small title={formatDateTime(p.updatedAt)}>{formatDateTime(p.updatedAt)}</small>
                    </div>
                    <div className="project-card-footer">
                      <a href={projectLink(p.projectId)}>Open workflow</a>
                      <Rename project={p} refresh={resource.retry} />
                      <DeleteProject project={p} refresh={resource.retry} />
                      <span className="project-card-links">
                        {p.activeJobs > 0 && <a href={projectLink(p.projectId, 'activity')}>Activity</a>}
                        {p.lastSuccessfulJobId && <a href={projectLink(p.projectId, 'results', p.lastSuccessfulJobId)}>Results</a>}
                      </span>
                    </div>
                  </article>
                )
              })}
            </div>
          )}
          {(cursor || nextCursor) && (
            <div className="pagination-bar">
              {cursor && <button type="button" className="outline" onClick={() => next()}>First page</button>}
              {nextCursor && <button type="button" className="outline" onClick={() => next(nextCursor)}>More projects</button>}
            </div>
          )}
        </>
      )}
    </Resource>
  )
}

export function Projects() {
  const [query, setQuery] = useState('')
  const [cursor, next] = useState<string>()
  return (
    <section className="sheet">
      <div className="sheet-toolbar">
        <h1>Projects</h1>
        <input type="search" name="projectSearch" autoComplete="off" className="text-field sheet-search"
          aria-label="Search projects" placeholder="Search projects…"
          value={query} onChange={event => { setQuery(event.target.value); next(undefined) }} />
      </div>
      <Page query={query} cursor={cursor} next={next} />
    </section>
  )
}
