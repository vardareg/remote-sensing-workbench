import { afterEach, expect, it, vi } from 'vitest'
import { submitRun } from './runs'
import { getDraft } from './drafts'

const project = crypto.randomUUID()
const command = { requestId: crypto.randomUUID(), draftVersion: 3 }
const ticket = { jobId: crypto.randomUUID(), pipelineId: 'p-' + project, revision: 1 }

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('resolves a lost response without sending another command', async () => {
  const fetch = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce(Response.json(ticket))
  vi.stubGlobal('fetch', fetch)
  expect(await submitRun(project, command)).toEqual(ticket)
  expect(fetch.mock.calls[1][0]).toBe('/api/projects/' + project + '/runs/by-request/' + command.requestId)
  expect(fetch).toHaveBeenCalledTimes(2)
})

it('retries an unrecorded command only with the original key', async () => {
  vi.useFakeTimers()
  const fetch = vi.fn().mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValueOnce(Response.json({}, { status: 404 })).mockResolvedValueOnce(Response.json(ticket))
  vi.stubGlobal('fetch', fetch)
  const response = submitRun(project, command)
  await vi.runAllTimersAsync()
  expect(await response).toEqual(ticket)
  expect(fetch.mock.calls[2]).toEqual(fetch.mock.calls[0])
})

it('monitors a persisted admission failure without resubmission', async () => {
  const body = { jobId: ticket.jobId, code: 'EXECUTOR_ADMISSION_FAILED', detail: 'Full' }
  const fetch = vi.fn().mockResolvedValue(Response.json(body, { status: 503 }))
  vi.stubGlobal('fetch', fetch)
  expect(await submitRun(project, command)).toEqual({
    jobId: ticket.jobId, admission: { code: body.code, message: body.detail },
  })
  expect(fetch).toHaveBeenCalledTimes(1)
})

it('does not retry a stale run or accept another project draft', async () => {
  const fetch = vi.fn().mockResolvedValueOnce(Response.json({}, { status: 409 }))
    .mockResolvedValueOnce(Response.json({ projectId: crypto.randomUUID() }))
  vi.stubGlobal('fetch', fetch)
  await expect(submitRun(project, command)).rejects.toMatchObject({ status: 409 })
  await expect(getDraft(project)).rejects.toThrow('Unexpected response')
  expect(fetch).toHaveBeenCalledTimes(2)
})
