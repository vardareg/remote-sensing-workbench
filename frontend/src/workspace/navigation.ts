import { createContext, useEffect, useRef, useState } from 'react'
import { isUuid } from '../api/jobs'

export type Tab = 'workflow' | 'activity' | 'results'
export type ProjectRoute = { page: 'project', id: string, tab: Tab, job?: string }
export type Route =
  | ProjectRoute
  | { page: 'new', itemId?: string }
  | { page: 'library', itemId?: string }
  | { page: 'projects' | 'missing' }

export function projectLink(id: string, tab: Tab = 'workflow', job?: string) {
  return `#/projects/${id}/${tab}${job && tab !== 'workflow' ? '/' + job : ''}`
}

export function newProjectLink(itemId?: string) {
  return itemId && isUuid(itemId) ? `#/projects/new?item=${itemId}` : '#/projects/new'
}

export function libraryLink(itemId?: string) {
  return itemId && isUuid(itemId) ? `#/library?item=${itemId}` : '#/library'
}

export function parseRoute(hash: string, search = ''): Route {
  const project = new URLSearchParams(search).get('project')
  if (project !== null && !hash) {
    return isUuid(project) ? { page: 'project', id: project, tab: 'workflow' } : { page: 'missing' }
  }
  const [path, queryString = ''] = hash.split('?')
  const params = new URLSearchParams(queryString)
  if (!path || path === '#/' || path === '#/projects') return { page: 'projects' }
  if (path === '#/projects/new') {
    const itemId = params.get('item')
    return { page: 'new', itemId: itemId && isUuid(itemId) ? itemId : undefined }
  }
  if (path === '#/library') {
    const itemId = params.get('item')
    return { page: 'library', itemId: itemId && isUuid(itemId) ? itemId : undefined }
  }
  const match = /^#\/projects\/([^/]+)(?:\/(workflow|activity|results)(?:\/([^/]+))?)?$/.exec(path)
  if (!match || !isUuid(match[1]) || (match[3] && (!isUuid(match[3]) || match[2] === 'workflow'))) {
    return { page: 'missing' }
  }
  return { page: 'project', id: match[1], tab: (match[2] ?? 'workflow') as Tab, job: match[3] }
}

type Guard = () => Promise<unknown>
export const NavigationGuard = createContext<{ current?: Guard }>({})

function currentRoute() {
  return typeof window === 'undefined' ? parseRoute('') : parseRoute(location.hash, location.search)
}

export function useNavigation() {
  const [route, setRoute] = useState(currentRoute)
  const guard = useRef<Guard | undefined>(undefined)
  useEffect(() => {
    const url = new URL(location.href)
    if (url.searchParams.has('project')) {
      url.searchParams.delete('project')
      if (route.page === 'project') url.hash = projectLink(route.id, route.tab, route.job)
      else if (route.page === 'missing') url.hash = '#/missing'
      history.replaceState(history.state, '', url)
    }
    let previous = location.href
    let generation = 0
    const sync = async () => {
      const change = ++generation
      const next = currentRoute()
      const leaving = route.page === 'project' && (next.page !== 'project' || next.id !== route.id)
      if (leaving && guard.current) {
        try {
          await guard.current()
        } catch {
          if (change !== generation) return
          if (!window.confirm('Changes could not be saved. Discard them and leave this project?')) {
            history.replaceState(null, '', previous)
            return
          }
        }
      }
      if (change !== generation) return
      previous = location.href
      setRoute(next)
      window.scrollTo(0, 0)
    }
    window.addEventListener('hashchange', sync)
    return () => { generation++; window.removeEventListener('hashchange', sync) }
  }, [route])
  return { route, guard }
}
