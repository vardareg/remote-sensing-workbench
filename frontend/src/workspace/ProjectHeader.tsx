import type { ReactNode } from 'react'
import { projectLink, type ProjectRoute } from './navigation'
import { BrandMark } from './WorkspaceShell'

const TAB_LABELS = {
  workflow: 'Workflow',
  results: 'Results',
  activity: 'Activity',
} as const

export function ProjectHeader({ route, name, job, actions }: {
  route: ProjectRoute
  name: string
  job?: string
  actions?: ReactNode
}) {
  return (
    <>
      <header className="project-masthead">
        <div className="project-crumb">
          <a href="#/projects" className="crumb-back" aria-label="Back to projects">
            <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
              <path d="m15 18-6-6 6-6" />
            </svg>
          </a>
          <a href="#/projects" className="crumb-root">
            <BrandMark />
            <span>Projects</span>
          </a>
          <span className="crumb-sep" aria-hidden="true">/</span>
          <h1>{name}</h1>
        </div>
        <nav className="project-tabs" aria-label="Project">
          {(['workflow', 'results', 'activity'] as const).map(tab => (
            <a key={tab} href={projectLink(route.id, tab, job)} aria-current={route.tab === tab ? 'page' : undefined}>
              {TAB_LABELS[tab]}
            </a>
          ))}
        </nav>
        <div className="project-actions">{actions}</div>
      </header>
      <nav className="mobile-tabs" aria-label="Project sections">
        <a href={projectLink(route.id, 'workflow', job)} aria-current={route.tab === 'workflow' ? 'page' : undefined}>
          <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true">
            <rect x="3" y="5" width="6" height="5" rx="1" />
            <rect x="15" y="5" width="6" height="5" rx="1" />
            <rect x="9" y="14" width="6" height="5" rx="1" />
            <path d="M9 7.5h6M12 10v4" />
          </svg>
          <span>Workflow</span>
        </a>
        <a href={projectLink(route.id, 'results', job)} aria-current={route.tab === 'results' ? 'page' : undefined}>
          <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true">
            <rect x="3" y="4" width="18" height="16" rx="1" />
            <path d="m3 15 5-4 4 3 4-5 5 6" />
          </svg>
          <span>Results</span>
        </a>
        <a href={projectLink(route.id, 'activity', job)} aria-current={route.tab === 'activity' ? 'page' : undefined}>
          <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true">
            <circle cx="12" cy="12" r="9" />
            <path d="M12 7v5l3 2" />
          </svg>
          <span>Activity</span>
        </a>
      </nav>
    </>
  )
}
