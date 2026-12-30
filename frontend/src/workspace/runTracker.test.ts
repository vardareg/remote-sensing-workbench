import { afterEach, expect, it, vi } from 'vitest'
import type { Job } from '../api/jobs'
import { createRunTracker, lastSuccess, type Tracked } from './runTracker'

const job = (jobId: string, state: Job['state'] = 'SUCCEEDED'): Job => ({
  jobId, pipelineId: 'survey', revision: 1, submittedAt: '2026-12-25T12:00:00Z', updatedAt: '2026-12-25T12:00:01Z',
  provider: null, progress: 0, state, results: {}, stages: [], failure: null, startedAt: null, finishedAt: null,
})

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('shares one poll between Activity and the selected run and releases each terminal subscription', async () => {
  vi.useFakeTimers()
  const send = vi.fn().mockResolvedValueOnce(Response.json(job('first','QUEUED')))
    .mockResolvedValueOnce(Response.json(job('second','RUNNING')))
    .mockResolvedValueOnce(Response.json(job('first')))
    .mockResolvedValueOnce(Response.json(job('second','FAILED')))
  vi.stubGlobal('fetch', send)
  let items: Tracked[] = []
  const tracker = createRunTracker(next => { items = next })
  tracker.track({ jobId: 'first' })
  const leave = tracker.observeActivity(['first', 'second'])
  tracker.track({ jobId: 'second' })
  await vi.advanceTimersByTimeAsync(999)
  expect(send).toHaveBeenCalledTimes(2)
  expect(items.map(item => item.job?.state)).toEqual(['RUNNING', 'QUEUED'])
  await vi.advanceTimersByTimeAsync(1001)
  expect(items.map(item => item.job?.state)).toEqual(['FAILED', 'SUCCEEDED'])
  leave()
  tracker.observeActivity(['first', 'second'])
  tracker.clear()
  expect(send).toHaveBeenCalledTimes(4)
  // Clearing the project stops only live polling loops.
  expect(send.mock.calls.every(([, options]) => !options.signal.aborted)).toBe(true)
  expect(vi.getTimerCount()).toBe(0)
})

it('retains selection, active and visible jobs and the newest success when old results leave the switcher', async () => {
  vi.useFakeTimers()
  const send = vi.fn().mockImplementation(async (url: string) => {
    const id = url.split('/').at(-1)!
    const state = id === 'active' ? 'RUNNING' : id === 'last-success' ? 'SUCCEEDED' : 'FAILED'
    return Response.json(job(id, state))
  })
  vi.stubGlobal('fetch', send)
  let items: Tracked[] = []
  const tracker = createRunTracker(next => { items = next })
  tracker.select('selected')
  const leave = tracker.observeActivity(['visible'])
  for (const jobId of ['selected','last-success','active',...Array.from({ length: 60 }, (_, i) => String(i))]) {
    tracker.track({ jobId })
    await vi.advanceTimersByTimeAsync(0)
  }
  expect(items).toHaveLength(14)
  expect(items.map(i => i.jobId)).toEqual(expect.arrayContaining(['selected','last-success','visible','active']))
  expect(lastSuccess(items)?.jobId).toBe('last-success')
  expect(items.some(i => i.jobId === '0')).toBe(false)
  leave()
  tracker.select('0')
  tracker.track({ jobId:'0' })
  await vi.advanceTimersByTimeAsync(0)
  expect(items[0].job?.jobId).toBe('0')
  expect(items).toHaveLength(12)
  expect(send.mock.calls.filter(([url]) => url === '/api/jobs/0')).toHaveLength(2)
  tracker.clear()
  expect(vi.getTimerCount()).toBe(0)
  expect(send.mock.calls.filter(([, options]) => options.signal.aborted)).toHaveLength(1)
})

it('can retry a failed status lookup without duplicating the new subscription', async () => {
  vi.useFakeTimers()
  const send = vi.fn().mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockResolvedValueOnce(Response.json(job('retry')))
  vi.stubGlobal('fetch', send)
  const publish = vi.fn()
  const tracker = createRunTracker(publish)
  tracker.track({ jobId:'retry' })
  await vi.advanceTimersByTimeAsync(5)
  expect(publish.mock.lastCall?.[0][0].error).toContain('503')
  tracker.track({ jobId:'retry' })
  tracker.track({ jobId:'retry' })
  await vi.advanceTimersByTimeAsync(5)
  expect(send).toHaveBeenCalledTimes(2)
  expect(publish.mock.lastCall?.[0][0]).toMatchObject({ job:job('retry'), error:undefined })
})
