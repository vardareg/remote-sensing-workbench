import { isUuid } from './jobs'
import type { Analysis, Page } from './library'
import type { Definition } from './pipelines'
import { request } from './platform'

export type ProjectSummary = {
  workflowMode?: "BASIC" | "ADVANCED" | null
  projectId: string
  pipelineId: string
  displayName: string
  projectVersion: number
  createdAt: string
  updatedAt: string
  lastSuccessfulJobId: string | null
  activeJobs: number
}
type ProjectCard = ProjectSummary & { firstItemId?: string | null, firstSource: string | null, sourceCount: number, analyses: string[] }
type Project = {
  project: ProjectSummary
  draft: { draftVersion: number, schemaVersion: number, baseRevision: number | null, document: Definition, uploadId: string | null }
}
export type CreateProject = { region?: import('../workflow/region').Region, displayName: string, itemId?: string,
  inputs?: { role: 'before' | 'after', itemId: string }[], analyses?: Analysis[] | ['EXPLORE'],
  workflowMode?: 'BASIC' | 'ADVANCED', selections?: ReturnType<typeof import('../workflow/operations').selections>, clientRequestId: string }

const root = '/api/projects'
const path = (id: string) => root + '/' + encodeURIComponent(id)
const headers = { 'Content-Type': 'application/json' }

function summary(p: ProjectSummary) {
  return p && (p.workflowMode == null || ['BASIC','ADVANCED'].includes(p.workflowMode)) && isUuid(p.projectId) && typeof p.pipelineId === 'string' && !!p.pipelineId
    && typeof p.displayName === 'string' && !!p.displayName.trim()
    && Number.isSafeInteger(p.projectVersion) && p.projectVersion > 0
    && Number.isFinite(Date.parse(p.createdAt)) && Number.isFinite(Date.parse(p.updatedAt))
    && (p.lastSuccessfulJobId === null || isUuid(p.lastSuccessfulJobId))
    && Number.isSafeInteger(p.activeJobs) && p.activeJobs >= 0
}

function valid({ project, draft }: Project) {
  return summary(project) && draft?.schemaVersion === 1 && (draft.uploadId === null || isUuid(draft.uploadId))
    && Number.isSafeInteger(draft.draftVersion) && draft.draftVersion > 0
    && (draft.baseRevision === null || Number.isSafeInteger(draft.baseRevision))
    && draft.document?.id === project.pipelineId
    && [draft.document.stages, draft.document.edges, draft.document.inputs, draft.document.results].every(Array.isArray)
}

export function listProjects(filters: Partial<Record<'q' | 'cursor' | 'limit', string>>, signal?: AbortSignal) {
  return request<Page<ProjectCard>>(root + '?' + new URLSearchParams(filters), { signal }, data =>
    Array.isArray(data.items) && data.items.every(p => summary(p)
      && (p.firstItemId == null || isUuid(p.firstItemId)) && Number.isSafeInteger(p.sourceCount) && p.sourceCount >= 0
      && (p.firstSource === null || (p.sourceCount > 0 && typeof p.firstSource === 'string'))
      && Array.isArray(p.analyses) && p.analyses.every(label => typeof label === 'string'))
    && (data.nextCursor === null || typeof data.nextCursor === 'string'))
}

export function getProject(id: string, signal?: AbortSignal) {
  return request<Project>(path(id), { signal }, data => valid(data) && data.project.projectId === id)
}

export function createProject(command: CreateProject, signal?: AbortSignal) {
  return request<Project>(root, { method: 'POST', headers, body: JSON.stringify(command), signal }, valid)
}

export function deleteProject(id: string) {
  return request<{projectId: string}>(path(id), { method: 'DELETE' }, result => result.projectId === id)
}

export function renameProject(id: string, displayName: string, expectedVersion: number, signal?: AbortSignal) {
  return request<ProjectSummary>(path(id), {
    method: 'PATCH', headers, body: JSON.stringify({ displayName, expectedVersion }), signal,
  }, data => summary(data) && data.projectId === id && data.projectVersion === expectedVersion + 1)
}
