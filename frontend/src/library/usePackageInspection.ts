import { useEffect, useEffectEvent } from 'react'
import { getImage, type Detail } from '../api/library'

export function usePackageInspection(id: string | undefined, onInspected: (detail: Detail) => void, onError: (message: string) => void) {
  const inspected = useEffectEvent(onInspected)
  const failed = useEffectEvent(onError)
  useEffect(() => {
    if (!id) return
    const controller = new AbortController()
    async function refresh(itemId: string) {
      try {
        const latest = await getImage(itemId, controller.signal)
        if (controller.signal.aborted) return
        if (latest.item.inspectionState === 'PENDING') {
          timer = setTimeout(() => void refresh(itemId), 1000)
        } else inspected(latest)
      } catch {
        if (!controller.signal.aborted) failed('Could not refresh inspection status. Reopen the package to try again.')
      }
    }
    let timer = setTimeout(() => void refresh(id), 1000)
    return () => { controller.abort(); clearTimeout(timer) }
  }, [id])
}
