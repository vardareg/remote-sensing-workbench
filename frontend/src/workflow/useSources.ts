import { useCallback, useEffect, useState } from 'react'
import type { Detail } from '../api/library'

type Result = { image?: Detail, error?: string }
export type Source = Result & { loading: boolean, retry: () => void }

// Several readers may share the same upload. Reuse its metadata across both
// editors and the area dialog, and never show a previous binding's response.
export function useSources(uploads: string[], read: (id: string, signal: AbortSignal) => Promise<Detail>) {
  const key = [...new Set(uploads)].sort().join(',')
  const [results, setResults] = useState<Map<string, Result>>(new Map())
  const [attempt, setAttempt] = useState(0)
  useEffect(() => {
    if (!key) return
    const controller = new AbortController()
    const { signal } = controller
    const entries = key.split(',').map(async id => {
      try {
        return [id, { image: await read(id, signal) }] as const
      } catch (error) {
        return [id, { error: error instanceof Error ? error.message : 'Image unavailable.' }] as const
      }
    })
    void Promise.all(entries).then(items => {
      if (!signal.aborted) setResults(new Map<string, Result>(items))
    })
    return () => controller.abort()
  }, [key, attempt, read])
  const retry = useCallback(() => { setResults(new Map()); setAttempt(n => n + 1) }, [])
  return (id?: string): Source => ({
    ...id && results.get(id),
    loading: !!id && !results.has(id),
    retry,
  })
}
