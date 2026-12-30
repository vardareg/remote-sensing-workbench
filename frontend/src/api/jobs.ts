import { request } from './platform'

export type Ticket = { jobId: string, admission?: { code: string, message: string } }

type Failure = {
  code: string
  message: string
  occurredAt: string
  stageId: string | null
}

type Progress = {
  progress: number
  startedAt: string | null
  finishedAt: string | null
  updatedAt: string
  failure: Failure | null
}

export type Output = { artifactId: string, type: string }
type Outputs = Record<string, Output>

function validOutputs(outputs: Outputs) {
  return outputs && typeof outputs === 'object' && !Array.isArray(outputs)
    && Object.values(outputs).every(item => item && isUuid(item.artifactId) && typeof item.type === 'string')
}

type Plugin = { pluginId: string, pluginVersion: string }
type State = 'RUNNING' | 'SUCCEEDED' | 'FAILED'

export type Stage = Progress & Plugin & {
  stageId: string
  planPosition: number
  state: State | 'PENDING' | 'SKIPPED'
  skipReason: string | null
  causalStageId: string | null
  outputs: Outputs
}

export type Job = Progress & {
  jobId: string
  pipelineId: string
  revision: number
  state: State | 'QUEUED'
  provider: (Plugin & { selection: 'DEFAULT' | 'EXPLICIT', capability: string }) | null
  submittedAt: string
  stages: Stage[]
  results: Outputs
}

export function isUuid(value: unknown): value is string {
  return typeof value === 'string' && /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(value)
}

function validProgress(data: Progress) {
  return Number.isInteger(data.progress) && data.progress >= 0 && data.progress <= 100
    && typeof data.updatedAt === 'string'
    && (data.startedAt === null || typeof data.startedAt === 'string')
    && (data.finishedAt === null || typeof data.finishedAt === 'string')
    && (data.failure === null || (data.failure && typeof data.failure.code === 'string'
      && typeof data.failure.message === 'string' && typeof data.failure.occurredAt === 'string'))
}

export function getJob(id: string, signal: AbortSignal) {
  return request<Job>(`/api/jobs/${encodeURIComponent(id)}`, { signal, cache: 'no-store' }, data =>
    data.jobId === id && typeof data.pipelineId === 'string' && Number.isSafeInteger(data.revision)
    && typeof data.submittedAt === 'string' && validProgress(data)
    && ['QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED'].includes(data.state)
    && (data.provider === null || (data.provider && typeof data.provider.pluginId === 'string'
      && typeof data.provider.pluginVersion === 'string' && ['EXPLICIT', 'DEFAULT'].includes(data.provider.selection)))
    && validOutputs(data.results) && Array.isArray(data.stages) && data.stages.every(stage =>
      stage && typeof stage.stageId === 'string' && typeof stage.pluginId === 'string'
      && typeof stage.pluginVersion === 'string' && Number.isInteger(stage.planPosition)
      && ['PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED'].includes(stage.state)
      && validOutputs(stage.outputs) && validProgress(stage) && (stage.skipReason === null || typeof stage.skipReason === 'string')
      && (stage.causalStageId === null || typeof stage.causalStageId === 'string'),
    ),
  )
}
