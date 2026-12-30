import { lazy, Suspense, useEffect, useRef } from 'react'
import { Projects } from '../projects/Projects'
import { newProjectLink, type Route } from './navigation'
import './workspace.css'

const ProjectEditor = lazy(() => import('./ProjectEditor'))
const NewProject = lazy(() => import('../projects/NewProject'))
const DataLibraryPage = lazy(() => import('../library/DataLibraryPage'))

export function BrandMark() {
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true" className="brand-mark">
      <path d="m3 8 9-4 9 4-9 4z" />
      <path d="m3 12.5 9 4 9-4" />
      <path d="m3 17 9 4 9-4" opacity="0.65" />
    </svg>
  )
}

export function TopMasthead({ active, cancel, itemId }: { itemId?: string, cancel?: () => void, active: 'projects' | 'library' | 'new' }) {
  return (
    <header className="masthead">
      <div className="masthead-brand">
        <a href="#/projects" className="brand-link" aria-label="Remote Sensing Platform">
          <BrandMark />
          <span>Remote Sensing Platform</span>
        </a>
      </div>
      <nav className="masthead-nav" aria-label="Workspace">
        <a href="#/projects" aria-current={active === 'projects' ? 'page' : undefined}>Projects</a>
        <a href="#/library" aria-current={active === 'library' ? 'page' : undefined}>Data Library</a>
      </nav>
      <div className="masthead-actions">
        {active === 'new' ? <a href="#/projects" onClick={cancel}>Cancel</a> : <a className="action" href={newProjectLink(itemId)}>
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" aria-hidden="true">
            <path d="M12 5v14M5 12h14" />
          </svg>
          New project
        </a>}
      </div>
    </header>
  )
}

export function WorkspaceShell({ route }: { route: Route }) {
  const main = useRef<HTMLElement>(null)
  const mounted = useRef(false)
  useEffect(() => {
    const label = route.page === 'projects' ? 'Projects'
      : route.page === 'library' ? 'Data Library'
      : route.page === 'new' ? 'New project'
      : route.page === 'project' ? `${route.tab[0].toUpperCase()}${route.tab.slice(1)}`
      : 'Page unavailable'
    document.title = `${label} | Remote Sensing Platform`
    if (!mounted.current) {
      mounted.current = true
      return
    }
    main.current?.focus({ preventScroll: true })
  }, [route])
  return (
    <div className="workspace">
      <a className="skip" href="#main-content" onClick={event => {
        event.preventDefault()
        main.current?.focus()
      }}>Skip to content</a>
      <main id="main-content" ref={main} tabIndex={-1}>
        <Suspense fallback={<p className="route-loading" role="status">Opening workspace…</p>}>
          {route.page === 'projects' && <>
            <TopMasthead active="projects" />
            <Projects />
          </>}
          {route.page === 'library' && <DataLibraryPage initialItemId={route.itemId} />}
          {route.page === 'new' && <>
            <NewProject key={route.itemId ?? 'new'} initialItemId={route.itemId} />
          </>}
          {route.page === 'project' && <ProjectEditor key={route.id} route={route} />}
          {route.page === 'missing' && <>
            <TopMasthead active="projects" />
            <section className="sheet">
              <h1>Page unavailable</h1>
              <p>This link is incomplete or invalid.</p>
              <a className="action" href="#/projects">Back to projects</a>
            </section>
          </>}
        </Suspense>
      </main>
    </div>
  )
}
