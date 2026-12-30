import { useEffect, useState, type ReactNode } from 'react'

export type Result<T> =
  | { status: 'loading' }
  | { status: 'error', message: string }
  | { status: 'ready', data: T }

export function useResource<T>(load: (signal: AbortSignal) => Promise<T>, key?: string) {
  const [current, setCurrent] = useState<{ key?: string, result: Result<T> }>({ key, result: { status: 'loading' } })
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    const controller = new AbortController()
    const { signal } = controller
    load(signal).then(data => {
      if (!signal.aborted) setCurrent({ key, result: { status: 'ready', data } })
    }).catch(error => {
      if (!signal.aborted) setCurrent({ key, result: { status: 'error', message: error.message } })
    })
    return () => controller.abort()
  }, [load, attempt, key])

  function retry() {
    setCurrent({ key, result: { status: 'loading' } })
    setAttempt(value => value + 1)
  }
  // Hide a previous query's data and cursors immediately, before the next effect.
  // Refreshing the same query keeps the current controls and focus in place.
  const result: Result<T> = current.key === key ? current.result : { status: 'loading' }
  return { result, retry }
}

export function Resource<T>({ result, retry, label, children }: {
  result: Result<T>
  retry: () => void
  label: string
  children: (data: T) => ReactNode
}) {
  if (result.status === 'loading') return <p role="status">Loading {label}…</p>
  if (result.status === 'error') return (
    <div role="alert">
      <p>Could not load {label}. {result.message}</p>
      <button type="button" onClick={retry}>Retry {label}</button>
    </div>
  )
  return children(result.data)
}
