import { useEffect, useRef, useState } from 'react'

export function RestoreDialog({ revision, restore, close }: {
  revision: number
  restore: (revision: number) => Promise<void>
  close: () => void
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const active = useRef(false)
  const [error, setError] = useState('')
  const [pending, setPending] = useState(false)
  useEffect(() => {
    const el = dialog.current
    if (!el) return
    active.current = true
    if (!el.open) el.showModal()
    return () => {
      active.current = false
      if (el.open) el.close()
    }
  }, [])
  return (
    <dialog className="restore-dialog" ref={dialog} aria-labelledby="restore-title"
      onCancel={event => { if (pending) event.preventDefault() }}
      onClose={event => { if (active.current && !event.currentTarget.open) close() }}>
      <h2 id="restore-title">Restore version {revision}?</h2>
      <p>This replaces your draft with a copy. Choose input files again and review the default engine before running.</p>
      <p>Saved versions and results stay unchanged. Use Undo in Workflow to recover your previous draft.</p>
      {error && <p role="alert">{error}</p>}
      <div className="restore-actions">
        <button type="button" className="outline" disabled={pending} onClick={close}>Cancel</button>
        <button type="button" className="primary" disabled={pending} onClick={async () => {
          setPending(true)
          try {
            await restore(revision)
            close()
          } catch (cause) {
            setError(cause instanceof Error ? cause.message : 'Restore failed.')
            setPending(false)
          }
        }}>
          {pending ? 'Restoring…' : 'Restore copy'}
        </button>
      </div>
    </dialog>
  )
}
