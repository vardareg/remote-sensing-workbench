import { renderToStaticMarkup } from 'react-dom/server'
import { afterEach, expect, it, vi } from 'vitest'
import { getJob, type Job, type Stage } from '../api/jobs'
import { rejectedIssues } from '../api/pipelines'
import { submitRun } from '../api/runs'
import { type Provider } from '../api/platform'
import { formatDateTimeFull } from '../format'
import { JobDetails } from './JobMonitor'
import { pollJob } from './poll'
import { providerOptions } from './RunForm'

const jobId = 'd072a660-71ec-41bb-a52b-6e67fa3b2e8b'
const timestamp = '2026-12-24T12:30:00Z'
const job: Job = {
  jobId, pipelineId: 'analysis', revision: 2, state: 'RUNNING', progress: 23,
  provider: { pluginId: 'engine', pluginVersion: '1', selection: 'DEFAULT', capability: 'raster.prepare' },
  submittedAt: timestamp, startedAt: timestamp, updatedAt: timestamp, finishedAt: null,
  failure: null, stages: [], results: {},
}
const projectId = '1fcb0541-e3a6-48fb-a468-9bd11b466d46'
const requestId = '019aec13-deee-4d48-afbf-d42b1d70ddf9'

function delayedResponse() {
  let resolve!: (response: Response) => void
  const promise = new Promise<Response>(done => { resolve = done })
  return { promise, resolve }
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('uses only matching providers and preserves an unavailable default without substitution', () => {
  const provider: Provider = {
    id: 'first', displayName: 'First', version: '1', capability: 'prepare',
    ready: false, reason: 'Offline', defaultProvider: true,
  }
  const ready = { ...provider, id: 'second', ready: true, defaultProvider: false, reason: null }
  const options = providerOptions([provider, ready, { ...ready, capability: 'other' }], 'prepare')
  expect(options.map(option => option.value)).toEqual(['', 'first', 'second'])
  expect(options[0].provider?.reason).toBe('Offline')
  expect(options[2].provider?.ready).toBe(true)
  expect(providerOptions([ready], 'prepare')[0].provider).toBeUndefined()
})

it.each([{ draftVersion: 3 }, { replayOf: jobId }])('submits a project run for %o', async target => {
  const command = { requestId, ...target }
  const accepted = { jobId, pipelineId: job.pipelineId, revision: 2 }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(accepted, { status: 202 }))
  vi.stubGlobal('fetch', fetch)
  expect(await submitRun(projectId, command)).toEqual(accepted)
  expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/projects/' + projectId + '/runs', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(command),
  })
})

it('retains a persisted admission failure and reports validation errors without retrying', async () => {
  const admission = { code: 'EXECUTOR_ADMISSION_FAILED', message: 'Full' }
  const issues = [{ code: 'UNKNOWN_PROVIDER', message: 'Missing', location: 'provider' }]
  const fetch = vi.fn()
    .mockResolvedValueOnce(Response.json({ jobId, code: admission.code, detail: 'Full' }, { status: 503 }))
    .mockResolvedValueOnce(Response.json({ valid: false, issues }, { status: 422 }))
  vi.stubGlobal('fetch', fetch)
  const command = { requestId, draftVersion: 1 }
  expect(await submitRun(projectId, command)).toEqual({ jobId, admission })
  expect(await submitRun(projectId, command).catch(rejectedIssues)).toEqual(issues)
  expect(fetch).toHaveBeenCalledTimes(2)
})

it('recovers an accepted run by request ID after a transient failure', async () => {
  const accepted = { jobId, pipelineId: job.pipelineId, revision: 2 }
  const fetch = vi.fn()
    .mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockResolvedValueOnce(Response.json(accepted))
  vi.stubGlobal('fetch', fetch)
  expect(await submitRun(projectId, { requestId, draftVersion: 2 })).toEqual(accepted)
  expect(fetch.mock.calls[1][0]).toBe('/api/projects/' + projectId + '/runs/by-request/' + requestId)
  expect(fetch).toHaveBeenCalledTimes(2)
})

it('rejects details from another job', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...job, jobId: 'another' })))
  await expect(getJob(jobId, new AbortController().signal)).rejects.toThrow('Unexpected response')
})

it.each(['SUCCEEDED', 'FAILED'])('stops after an immediately terminal %s response', async state => {
  vi.useFakeTimers()
  const fetch = vi.fn().mockResolvedValue(Response.json({ ...job, state, finishedAt: timestamp }))
  vi.stubGlobal('fetch', fetch)
  const replace = vi.fn()
  const stop = pollJob(jobId, replace, vi.fn())
  await vi.advanceTimersByTimeAsync(5000)
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(replace).toHaveBeenCalledWith(expect.objectContaining({ state }))
  stop()
})

it('waits for a slow read to finish before scheduling and replaces snapshots including lower progress', async () => {
  vi.useFakeTimers()
  const slow = delayedResponse()
  const next = { ...job, state: 'FAILED', progress: 12, finishedAt: timestamp }
  const fetch = vi.fn().mockReturnValueOnce(slow.promise).mockResolvedValueOnce(Response.json(next))
  vi.stubGlobal('fetch', fetch)
  const replace = vi.fn()
  const stop = pollJob(jobId, replace, vi.fn())
  await vi.advanceTimersByTimeAsync(5000)
  expect(fetch).toHaveBeenCalledTimes(1)
  slow.resolve(Response.json(job))
  await vi.advanceTimersByTimeAsync(999)
  expect(replace).toHaveBeenCalledExactlyOnceWith(job)
  await vi.advanceTimersByTimeAsync(5000)
  expect(replace).toHaveBeenLastCalledWith(next)
  expect(fetch).toHaveBeenCalledTimes(2)
  stop()
})

it('aborts in-flight requests, ignores late responses and clears pending timers on navigation', async () => {
  vi.useFakeTimers()
  const late = delayedResponse()
  const fetch = vi.fn().mockReturnValueOnce(late.promise).mockResolvedValueOnce(Response.json({ ...job, state: 'QUEUED' }))
  vi.stubGlobal('fetch', fetch)
  const replace = vi.fn()
  const failed = vi.fn()
  const stop = pollJob(jobId, replace, failed)
  stop()
  expect(fetch.mock.calls[0][1].signal.aborted).toBe(true)
  late.resolve(Response.json(job))
  await vi.advanceTimersByTimeAsync(2000)
  expect(replace).not.toHaveBeenCalled()
  expect(failed).not.toHaveBeenCalled()
  const close = pollJob(jobId, replace, failed)
  await vi.advanceTimersByTimeAsync(100)
  expect(vi.getTimerCount()).toBe(1)
  close()
  expect(vi.getTimerCount()).toBe(0)
})

it('reports a failed read without polling indefinitely', async () => {
  vi.useFakeTimers()
  const fetch = vi.fn().mockResolvedValue(new Response(null, { status: 404 }))
  vi.stubGlobal('fetch', fetch)
  const failed = vi.fn()
  const stop = pollJob(jobId, vi.fn(), failed)
  await vi.advanceTimersByTimeAsync(5000)
  expect(failed).toHaveBeenCalledWith(expect.objectContaining({ status: 404 }))
  expect(fetch).toHaveBeenCalledTimes(1)
  stop()
})

it('shows provider, ordered stages, progress, UTC times and failure and skip causes', () => {
  const failure = { code: 'FAILED_PLUGIN', message: 'Invalid raster', occurredAt: timestamp, stageId: 'ingest' }
  const stage: Stage = {
    stageId: 'ingest', planPosition: 0, pluginId: 'reader', pluginVersion: '1', state: 'FAILED',
    progress: 46, startedAt: timestamp, finishedAt: timestamp, updatedAt: timestamp,
    failure, skipReason: null, causalStageId: null, outputs: {},
  }
  const skipped: Stage = {
    ...stage, stageId: 'prepare', planPosition: 1, state: 'SKIPPED', progress: 0,
    failure: null, skipReason: 'FAIL_FAST_AFTER_STAGE_FAILURE', causalStageId: 'ingest',
  }
  const html = renderToStaticMarkup(<JobDetails job={{ ...job, state: 'FAILED', failure, stages: [skipped, stage] }} />)
  expect(html.indexOf('1. ingest')).toBeLessThan(html.indexOf('2. prepare'))
  expect(html).toContain('aria-label="Execution order"')
  expect(html).toContain('0 of 2 stages succeeded')
  for (const value of ['engine v1', 'DEFAULT', '23%', '46%', '12:30:00', 'Invalid raster', 'FAIL_FAST_AFTER_STAGE_FAILURE']) {
    expect(html).toContain(value)
  }
})

it('shows version and execution details in project activity with UTC timestamps', () => {
  const done = { ...job, state: 'SUCCEEDED' as const, submittedAt: '2026-12-25T01:30:00+03:00' }
  const html = renderToStaticMarkup(<JobDetails job={done} />)
  expect(html).toContain('22:30:00')
  expect(html).toContain('Revision 2')
  expect(html).toContain('Execution details')
  expect(html).not.toContain('href="#results"')
})

it('renders failure time locally and reserves UTC for the full timestamp', () => {
  const occurredAt = '2026-12-28T22:30:00Z'
  const failure = { code: 'FAILED_PLUGIN', message: 'Invalid raster', occurredAt, stageId: 'ingest' }
  const html = renderToStaticMarkup(<JobDetails job={{ ...job, state: 'FAILED', failure }} />)
  const detail = html.split('class="job-failure"')[1].split('</time>')[0]
  expect(detail).toContain('title="2026-12-28T22:30:00.000Z UTC"')
  expect(detail).toContain(formatDateTimeFull(occurredAt))
  expect(html).not.toContain('</time> UTC')
})
