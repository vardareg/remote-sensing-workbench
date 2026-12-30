import { isUuid, type Job, type Output, type Ticket } from './jobs'
import { ApiError, request } from './platform'

export type Command = { requestId: string } & ({ draftVersion: number } | { replayOf: string })
type Accepted = Ticket & { revision: number, pipelineId: string }
export type RunDetail = {
  outputLabels?: Record<string,string>
  jobId: string, revision: number, inputNames: Record<string, string>, inputIds?: Record<string,string>,
  provider: string | null, providerVersion: string | null, analyses: string[], replayBlock: string | null
}

const root = (id: string) => '/api/projects/' + encodeURIComponent(id) + '/runs'
const valid = (data: Accepted) => isUuid(data.jobId) && typeof data.pipelineId === 'string'
  && Number.isSafeInteger(data.revision) && data.revision > 0

export function geoTiffUrl(project: string, job: Job, layer: Output & { numericGeoTiff?: boolean }) {
  if (job.state !== 'SUCCEEDED' || layer.type !== 'DERIVED_RASTER' || layer.numericGeoTiff !== true
    || !isUuid(project) || !isUuid(job.jobId) || !isUuid(layer.artifactId)) return
  // A bundle can be the only named result. Its raster children are stage outputs.
  const published = job.stages.some(stage => stage.state === 'SUCCEEDED' && Object.values(stage.outputs)
    .some(output => output.type === layer.type && output.artifactId === layer.artifactId))
  if (published) return root(project) + '/' + job.jobId + '/layers/' + layer.artifactId + '/geotiff'
}

export function currentRuns(id: string, signal: AbortSignal) {
  return request<string[]>(root(id) + '/current', { signal }, data => Array.isArray(data) && data.every(isUuid))
}

export function runDetail(id: string, job: string, signal?: AbortSignal) {
  return request<RunDetail>(root(id) + '/' + encodeURIComponent(job), { signal }, data =>
    (data.outputLabels === undefined || data.outputLabels && typeof data.outputLabels === 'object'
      && !Array.isArray(data.outputLabels) && Object.values(data.outputLabels).every(v => typeof v === 'string'))
    && data.jobId === job && Number.isSafeInteger(data.revision) && data.inputNames
    && (!data.inputIds || Object.values(data.inputIds).every(isUuid))
    && Object.values(data.inputNames).every(name => typeof name === 'string')
    && Array.isArray(data.analyses) && data.analyses.every(name => typeof name === 'string')
    && [data.provider, data.providerVersion, data.replayBlock].every(s => s === null || typeof s === 'string'))
}

export function lookupRun(id: string, key: string, signal?: AbortSignal) {
  return request(root(id) + '/by-request/' + encodeURIComponent(key), { signal }, valid)
}

async function send(id: string, command: Command, signal?: AbortSignal): Promise<Ticket> {
  try {
    return await request(root(id), {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(command), signal,
    }, valid)
  } catch (cause) {
    if (cause instanceof ApiError && cause.status === 503) {
      const body = cause.body as { jobId?: string, code?: string, detail?: string } | null
      if (body?.code === 'EXECUTOR_ADMISSION_FAILED' && isUuid(body.jobId)) {
        return { jobId: body.jobId, admission: { code: body.code, message: body.detail ?? 'Admission failed.' } }
      }
    }
    throw cause
  }
}

export async function submitRun(id: string, command: Command, signal?: AbortSignal): Promise<Ticket> {
  try {
    return await send(id, command, signal)
  } catch (error) {
    if (signal?.aborted || (error instanceof ApiError && error.status < 500)) throw error
    try {
      return await lookupRun(id, command.requestId, signal)
    } catch (missing) {
      if (!(missing instanceof ApiError && missing.status === 404)) throw missing
      await new Promise(resolve => setTimeout(resolve, 350))
      signal?.throwIfAborted()
      return send(id, command, signal)
    }
  }
}
