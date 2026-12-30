import { afterEach, expect, it, vi } from 'vitest'
import { createExpansionCache } from './expansionCache'

const output = (n: number) => ({
  type: 'SPECTRAL_PROFILE', artifactId: '00000000-0000-4000-8000-' + String(n).padStart(12, '0'),
})
const metadata = (n: number) => ({ ...output(n), profileUrl: '/api/artifacts/' + output(n).artifactId + '/profile' })
const signal = new AbortController().signal

afterEach(() => vi.unstubAllGlobals())

it('shares the underlying read, isolates cancellation and never starts an already aborted lookup', async () => {
  let done!: (value: Response) => void
  const send = vi.fn().mockReturnValue(new Promise<Response>(resolve => { done = resolve }))
  vi.stubGlobal('fetch', send)
  const first = new AbortController()
  const cache = createExpansionCache()
  const a = cache.read(output(1), first.signal)
  const b = cache.read(output(1), signal)
  first.abort()
  await expect(cache.read(output(2), first.signal)).rejects.toMatchObject({ name: 'AbortError' })
  expect(send).toHaveBeenCalledTimes(1)
  expect(send.mock.calls[0][1].signal.aborted).toBe(false)
  done(Response.json(metadata(1)))
  await expect(a).rejects.toMatchObject({ name: 'AbortError' })
  await expect(b).resolves.toEqual({ SPECTRAL_PROFILE: metadata(1) })
  await cache.read(output(1), signal)
  expect(send).toHaveBeenCalledTimes(1)
})

it('evicts the least recently used entry, retries failures and drops completed data on exit', async () => {
  const send = vi.fn().mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockImplementation(async (url: string) => Response.json(metadata(Number(url.slice(-12)))))
  vi.stubGlobal('fetch', send)
  const cache = createExpansionCache(2)
  const inspect = (n: number) => cache.read(output(n), signal)
  await expect(inspect(1)).rejects.toThrow('503')
  for (const n of [1,2,1,3,1,2]) await expect(inspect(n)).resolves.toEqual({ SPECTRAL_PROFILE: metadata(n) })
  expect(send.mock.calls.map(([url]) => url)).toEqual([1,1,2,3,2].map(n => '/api/artifacts/' + output(n).artifactId))
  cache.clear()
  await inspect(2)
  expect(send).toHaveBeenCalledTimes(6)
})

it('invalidates outstanding work on exit and ignores a late completion after reopening', async () => {
  let done!: (value: Response) => void
  const send = vi.fn().mockReturnValueOnce(new Promise<Response>(resolve => { done = resolve }))
    .mockResolvedValueOnce(Response.json(metadata(1)))
  vi.stubGlobal('fetch', send)
  const cache = createExpansionCache()
  const old = cache.read(output(1), signal)
  cache.clear()
  expect(send.mock.calls[0][1].signal.aborted).toBe(true)
  const next = cache.read(output(1), signal)
  done(Response.json(metadata(1)))
  await expect(old).rejects.toMatchObject({ name: 'AbortError' })
  await expect(next).resolves.toEqual({ SPECTRAL_PROFILE: metadata(1) })
  await cache.read(output(1), signal)
  expect(send).toHaveBeenCalledTimes(2)
})
