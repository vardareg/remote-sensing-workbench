import { isUuid } from './jobs'
import type { Page } from './library'
import { request } from './platform'

export const filters = ['all', 'runs', 'versions', 'changes'] as const
export type Filter = typeof filters[number]
export type Entry = {
  key: string, time: string, summary: string, actions: string[]
} & (
  | { kind: 'changes' }
  | { kind: 'versions', revision: number }
  | { kind: 'runs', revision: number, state: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED',
      inputs: Record<string, string>, provider: string | null, replayedFrom: string | null,
      failedStage: string | null, failure: string | null }
)

function valid(item: Entry, filter: Filter) {
  if (!item || !Number.isFinite(Date.parse(item.time)) || typeof item.summary !== 'string'
      || !Array.isArray(item.actions) || !item.actions.every(a => typeof a === 'string')
      || !(filter === 'all' || item.kind === filter)) return false
  if (item.kind === 'changes') return isUuid(item.key)
  if (!Number.isSafeInteger(item.revision) || item.revision < 1) return false
  if (item.kind === 'versions') return item.key === String(item.revision)
  return item.kind === 'runs' && isUuid(item.key) && ['QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED'].includes(item.state)
    && item.inputs && typeof item.inputs === 'object' && !Array.isArray(item.inputs)
    && Object.values(item.inputs).every(name => typeof name === 'string')
    && (item.replayedFrom === null || isUuid(item.replayedFrom))
    && [item.provider, item.failure, item.failedStage].every(value => value === null || typeof value === 'string')
}

export function activity(project: string, filter: Filter, cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ kind: filter, limit: '10' })
  if (cursor) query.set('cursor', cursor)
  return request<Page<Entry>>('/api/projects/' + encodeURIComponent(project) + '/activity?' + query, { signal },
    data => Array.isArray(data.items) && data.items.every(item => valid(item, filter))
      && (data.nextCursor === null || typeof data.nextCursor === 'string'))
}
