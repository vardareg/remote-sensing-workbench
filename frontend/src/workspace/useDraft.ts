import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { putDraft, restoreDraft, type Content, type Draft } from '../api/drafts'
import { ApiError } from '../api/platform'

type Status = 'Saved' | 'Unsaved' | 'Saving…' | 'Conflict' | 'Save failed'

class SavePaused extends Error {}

// Saved-state comparison and undo history share the same content identity.
export type DraftSnapshot = { key: string, content: Content }

export function draftSnapshot(content: Content): DraftSnapshot {
  return { content, key: JSON.stringify(content) }
}

export function useDraft(initial: Draft, { content, key }: DraftSnapshot, paused = false) {
  const [status, setStatus] = useState<Status>('Saved')
  const version = useRef(initial.draftVersion)
  const saved = useRef(key)
  const latest = useRef(content)
  const latestKey = useRef(key)
  const active = useRef<Promise<number> | null>(null)
  const lifetime = useRef(new AbortController())
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const suspended = useRef(paused)
  const conflict = useRef(false)

  useLayoutEffect(() => {
    const controller = new AbortController()
    lifetime.current = controller
    return () => controller.abort()
  }, [])

  function flush(): Promise<number> {
    clearTimeout(timer.current)
    if (active.current) return active.current
    if (conflict.current) return Promise.reject(new Error('Reload the latest draft before running.'))
    const { signal } = lifetime.current
    async function drain() {
      while (saved.current !== latestKey.current) {
        // A catalogue refresh can fail while the previous write is in flight.
        if (suspended.current) throw new SavePaused('Resolve the catalogue changes before saving.')
        const pending = latest.current
        const pendingKey = latestKey.current
        setStatus('Saving…')
        const result = await putDraft(initial.projectId, version.current, pending, signal)
        signal.throwIfAborted()
        version.current = result.draftVersion
        saved.current = pendingKey
      }
      setStatus('Saved')
      return version.current
    }
    active.current = drain().catch(error => {
      if (!signal.aborted) {
        conflict.current = error instanceof ApiError && error.status === 409
        setStatus(error instanceof SavePaused ? 'Unsaved' : conflict.current ? 'Conflict' : 'Save failed')
      }
      throw error
    }).finally(() => { active.current = null })
    return active.current
  }

  useLayoutEffect(() => {
    suspended.current = paused
    latest.current = content
    latestKey.current = key
    if (conflict.current || active.current) return
    if (saved.current === key) {
      setStatus('Saved')
      return
    }
    setStatus('Unsaved')
    if (paused) return
    timer.current = setTimeout(() => void flush().catch(() => {}), 450)
    return () => clearTimeout(timer.current)
  }, [key, paused])

  useEffect(() => {
    if (status === 'Saved') return
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = true }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [status])

  async function restoreVersion(revision: number, apply: (next: Draft) => Content) {
    const expected = await flush()
    const { signal } = lifetime.current
    signal.throwIfAborted()
    try {
      const next = await restoreDraft(initial.projectId, expected, revision, signal)
      signal.throwIfAborted()
      version.current = next.draftVersion
      // The server deliberately clears layout. Treat the computed layout like a fresh load.
      saved.current = JSON.stringify(apply(next))
      setStatus('Saved')
    } catch (cause) {
      if (!signal.aborted && cause instanceof ApiError && cause.status === 409) {
        conflict.current = true
        setStatus('Conflict')
      }
      throw cause
    }
  }

  return { status, flush, restoreVersion }
}
