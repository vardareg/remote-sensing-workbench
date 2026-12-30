import type { Job, Ticket } from '../api/jobs'
import { pollJob } from '../jobs/poll'

export type Tracked = Ticket & { job?: Job, error?: string }

// Keep a page of recent jobs in the switcher. Older jobs can still be opened
// from Activity and are rechecked through the project-scoped detail route.
const RECENT_JOBS = 10

export function lastSuccess(items: Tracked[]) {
  let latest: Job | undefined
  for (const { job } of items) {
    if (job?.state !== 'SUCCEEDED') continue
    const order = latest ? Date.parse(job.submittedAt) - Date.parse(latest.submittedAt) : 0
    if (!latest || order > 0 || order === 0 && job.jobId.localeCompare(latest.jobId) > 0) latest = job
  }
  return latest
}

// A project owns one subscription per active job. Completed snapshots and
// their cancellation functions have different lifetimes.
export function createRunTracker(publish: (items: Tracked[]) => void) {
  const watchers = new Map<string, () => void>()
  let items: Tracked[] = []
  let selected: string | undefined
  let visible = new Set<string>()

  function update(ticket: Tracked) {
    const next = items.some(item => item.jobId === ticket.jobId)
      ? items.map(item => item.jobId === ticket.jobId ? { ...item, ...ticket } : item)
      : [ticket, ...items]
    const latest = lastSuccess(next)?.jobId
    items = next.filter(({ jobId }, index) => index < RECENT_JOBS || watchers.has(jobId)
      || jobId === selected || jobId === latest || visible.has(jobId))
    publish(items)
  }

  function track(ticket: Ticket) {
    const id = ticket.jobId
    if (watchers.has(id) || items.some(item => item.jobId === id && item.job)) return
    update({ ...ticket, error: undefined })
    watchers.set(id, pollJob(id, job => {
      if (job.state === 'SUCCEEDED' || job.state === 'FAILED') watchers.delete(id)
      update({ jobId: id, job })
    }, failure => {
      watchers.delete(id)
      update({ jobId: id, job: undefined, error: failure.message })
    }))
  }

  function observeActivity(ids: string[]) {
    visible = new Set(ids)
    for (const jobId of visible) track({ jobId })
    return () => visible.clear()
  }

  function clear() {
    watchers.forEach(stop => stop())
    watchers.clear()
    visible.clear()
    items = []
  }

  return { track, observeActivity, clear, select: (id?: string) => { selected = id } }
}
