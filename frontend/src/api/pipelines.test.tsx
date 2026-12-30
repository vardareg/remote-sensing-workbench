import { afterEach, expect, it, vi } from 'vitest'
import { load, rejectedIssues, validate, type Definition } from './pipelines'

const draft: Definition = {
  id: 'sample', revision: 1, name: 'Example', parameters: {},
  stages: [], edges: [], inputs: [], results: [],
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.useRealTimers()
})

it('validates transiently without creating a revision', async () => {
  const report = { valid: false, issues: [{ code: 'EMPTY_GRAPH', location: 'stages', message: 'Empty' }] }
  const fetch = vi.fn().mockResolvedValue(Response.json(report))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect(await validate(draft, signal)).toEqual(report)
  expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/pipelines/validate', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(draft), signal,
  })
})

it('rejects a late successful report even when the transport ignores cancellation', async () => {
  vi.useFakeTimers()
  vi.stubGlobal('fetch', () => new Promise(resolve => {
    setTimeout(() => resolve(Response.json({ valid: true, issues: [] })), 200)
  }))
  const controller = new AbortController()
  const late = expect(validate(draft, controller.signal)).rejects.toMatchObject({ name: 'AbortError' })
  controller.abort()
  await vi.advanceTimersByTimeAsync(200)
  await late
})

it('reads the exact version selected in project history without publishing a revision', async () => {
  const next = { ...draft, revision: 2 }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(next))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect(await load(next.id, next.revision, signal)).toEqual(next)
  expect(fetch).toHaveBeenCalledExactlyOnceWith('/api/pipelines/sample/revisions/2', { signal })
})

it('rejects an unexpected revision', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(draft)))
  await expect(load('sample', 2)).rejects.toThrow('Unexpected response')
})

it('retains structured validation issues and distinguishes conflicts', async () => {
  const issues = [{ code: 'CYCLE', location: 'edges/e', message: 'Cycle' }]
  vi.stubGlobal('fetch', vi.fn()
    .mockResolvedValueOnce(Response.json({ valid: false, issues }, { status: 422 }))
    .mockResolvedValueOnce(Response.json({ detail: 'Conflict' }, { status: 409 })))
  const { signal } = new AbortController()
  expect(await validate(draft, signal).catch(rejectedIssues)).toEqual(issues)
  await expect(validate(draft, signal)).rejects.toMatchObject({ status: 409 })
})
