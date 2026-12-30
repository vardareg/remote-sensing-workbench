import { isUuid } from './jobs'
import type { Definition } from './pipelines'
import { request } from './platform'

export type InputBinding = { stageId: string, portName: string, artifactId: string }
export type Content = {
  outputLabels?: Record<string,string>
  document: Definition
  layout: Record<string, { x: number, y: number }>
  inputBindings: InputBinding[]
  providerPreference: string | null
}
export type Draft = Content & {
  projectId: string
  pipelineId: string
  schemaVersion: number
  draftVersion: number
  baseRevision: number | null
  updatedAt: string
}

export const draftPath = (id: string) => '/api/projects/' + encodeURIComponent(id) + '/draft'

function matches(id: string, data: Draft) {
  return data.projectId === id && data.schemaVersion === 1 && Number.isSafeInteger(data.draftVersion)
    && data.draftVersion > 0 && (data.baseRevision === null || Number.isSafeInteger(data.baseRevision))
    && typeof data.pipelineId === 'string' && data.document?.id === data.pipelineId
    && [data.document.stages, data.document.edges, data.document.inputs, data.document.results].every(Array.isArray)
    && typeof data.layout === 'object' && data.layout !== null && !Array.isArray(data.layout)
    && Object.values(data.layout).every(point => Number.isFinite(point?.x) && Number.isFinite(point?.y))
    && Array.isArray(data.inputBindings) && data.inputBindings.every(b =>
      typeof b?.stageId === 'string' && typeof b.portName === 'string' && isUuid(b.artifactId))
    && (data.providerPreference === null || typeof data.providerPreference === 'string')
}

export function getDraft(id: string, signal?: AbortSignal) {
  return request<Draft>(draftPath(id), { signal }, data => matches(id, data))
}

export function putDraft(id: string, expectedVersion: number, content: Content, signal?: AbortSignal) {
  return request<Draft>(draftPath(id), {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, signal,
    body: JSON.stringify({ ...content, expectedVersion, schemaVersion: 1 }),
  }, data => matches(id, data) && [expectedVersion, expectedVersion + 1].includes(data.draftVersion))
}

export function restoreDraft(id: string, expectedVersion: number, revision: number, signal: AbortSignal) {
  return request<Draft>(draftPath(id) + '/restore', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, signal,
    body: JSON.stringify({ expectedVersion, revision }),
  }, data => matches(id, data) && data.draftVersion === expectedVersion + 1)
}
