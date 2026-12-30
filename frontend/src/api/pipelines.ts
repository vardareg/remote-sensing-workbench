import { ApiError, request, type Value } from './platform'
import type { graph } from '../workflow/graph'

export type Definition = ReturnType<typeof graph> & {
  id: string
  name: string
  revision: number
  parameters: Record<string, Value>
}
export type Issue = { code: string, location: string, message: string }
export type Report = { valid: boolean, issues: Issue[] }

const root = '/api/pipelines'
const revisions = (id: string) => `${root}/${encodeURIComponent(id)}/revisions`

function isReport(data: unknown): data is Report {
  if (!data || typeof data !== 'object' || !('issues' in data) || !('valid' in data)) return false
  return Array.isArray(data.issues) && data.valid === (data.issues.length === 0)
    && data.issues.every(issue => issue && typeof issue.code === 'string'
      && typeof issue.location === 'string' && typeof issue.message === 'string')
}

export function rejectedIssues(error: unknown) {
  if (error instanceof ApiError && isReport(error.body)) return error.body.issues
  return []
}

function post(definition: Definition): RequestInit {
  return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(definition) }
}

function matches(id: string, revision: number) {
  return (data: Definition) => data.id === id && data.revision === revision
    && typeof data.name === 'string' && data.parameters != null && typeof data.parameters === 'object'
    && [data.stages, data.edges, data.inputs, data.results].every(Array.isArray)
}

export async function validate(definition: Definition, signal: AbortSignal) {
  const report = await request<Report>(root + '/validate', { ...post(definition), signal }, isReport)
  signal.throwIfAborted()
  return report
}

export function load(id: string, revision: number, signal?: AbortSignal) {
  return request(`${revisions(id)}/${revision}`, { signal }, matches(id, revision))
}
