import type { Output } from '../api/jobs'
import { expand, type Metadata } from '../api/results'

type Expansion = Record<string, Metadata>

// A Results view owns shared downloads. A caller can leave without cancelling
// another reader. Closing the whole view aborts outstanding work and frees it.
export function createExpansionCache(limit = 32) {
  const completed = new Map<string, Expansion>()
  const pending = new Map<string, Promise<Expansion>>()
  let lifetime = new AbortController()

  async function read(output: Output, signal: AbortSignal) {
    signal.throwIfAborted()
    const key = output.type + ':' + output.artifactId
    const hit = completed.get(key)
    if (hit) {
      completed.delete(key)
      completed.set(key, hit)
      return hit
    }
    let request = pending.get(key)
    if (!request) {
      const owner = lifetime.signal
      request = expand(output, owner).then(value => {
        owner.throwIfAborted()
        completed.set(key, value)
        if (completed.size > limit) completed.delete(completed.keys().next().value!)
        return value
      }).finally(() => {
        if (!owner.aborted) pending.delete(key)
      })
      pending.set(key, request)
    }
    const result = await request
    signal.throwIfAborted()
    return result
  }

  function clear() {
    lifetime.abort()
    lifetime = new AbortController()
    pending.clear()
    completed.clear()
  }

  return { read, clear }
}
