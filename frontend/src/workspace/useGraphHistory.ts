import { useLayoutEffect, useRef, useState } from 'react'
import type { Content } from '../api/drafts'
import type { StageNode, Wire } from '../workflow/graph'
import type { DraftSnapshot } from './useDraft'

type Snapshot = DraftSnapshot & { nodes: StageNode[], wires: Wire[] }

const GROUP_WINDOW_MS = 400

export function useGraphHistory(nodes: StageNode[], wires: Wire[], { content, key }: DraftSnapshot,
  restore: (value: Content, nodes: StageNode[], wires: Wire[]) => void) {
  const current = useRef<Snapshot>({ key, nodes, wires, content })
  const lastRecordedAt = useRef(0)
  const [past, setPast] = useState<Snapshot[]>([])
  const [future, setFuture] = useState<Snapshot[]>([])

  useLayoutEffect(() => {
    if (current.current.key === key || nodes.some(node => node.dragging)) return
    const now = Date.now()
    const previous = current.current
    current.current = { key, nodes, wires, content }
    // Coalesce rapid text edits so typing a label does not consume all 30 undo slots.
    if (now - lastRecordedAt.current > GROUP_WINDOW_MS || nodes.length !== previous.nodes.length
      || wires !== previous.wires || content.inputBindings.some(b => !previous.content.inputBindings.includes(b))
      || content.providerPreference !== previous.content.providerPreference) {
      setPast(items => [...items.slice(-29), previous])
    }
    lastRecordedAt.current = now
    setFuture([])
  }, [key, nodes, wires, content])

  function apply(value: Snapshot) {
    current.current = value
    lastRecordedAt.current = 0
    restore(value.content, value.nodes, value.wires)
  }
  return {
    undo: past.length ? () => {
      setFuture([...future, current.current])
      setPast(past.slice(0, -1))
      apply(past.at(-1)!)
    } : undefined,
    redo: future.length ? () => {
      setPast([...past, current.current])
      setFuture(future.slice(0, -1))
      apply(future.at(-1)!)
    } : undefined,
  }
}
