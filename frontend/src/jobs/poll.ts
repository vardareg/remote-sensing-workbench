import { getJob, type Job } from '../api/jobs'

export function pollJob(id: string, replace: (job: Job) => void, failed: (error: Error) => void) {
  const controller = new AbortController()
  const { signal } = controller
  let timer: ReturnType<typeof setTimeout>

  async function read() {
    try {
      const job = await getJob(id, signal)
      if (signal.aborted) return
      replace(job)
      if (job.state === 'RUNNING' || job.state === 'QUEUED') {
        timer = setTimeout(read, 1000)
      }
    } catch (error) {
      if (!signal.aborted) failed(error instanceof Error ? error : new Error('Cannot read job.'))
    }
  }

  void read()
  return () => {
    clearTimeout(timer)
    controller.abort()
  }
}
