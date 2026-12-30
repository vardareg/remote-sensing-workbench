import { renderToStaticMarkup } from 'react-dom/server'
import { expect, it, vi } from 'vitest'
import type { Content, Draft } from '../api/drafts'
import { draftSnapshot, useDraft } from './useDraft'
import { useGraphHistory } from './useGraphHistory'

it('serializes the same draft only once for autosave, history and the local recovery copy', () => {
  const content: Content = {
    document: { id: 'test', revision: 1, name: 'Test', parameters: {}, stages: [], edges: [], inputs: [], results: [] },
    layout: {}, inputBindings: [], outputLabels: {}, providerPreference: null,
  }
  const initial: Draft = { ...content, projectId:'project', pipelineId:'test', schemaVersion:1,
    draftVersion:1, baseRevision:1, updatedAt:'2026-12-29T00:00:00Z' }
  function Consumers() {
    const snapshot = draftSnapshot(content)
    const draft = useDraft(initial, snapshot)
    const history = useGraphHistory([], [], snapshot, () => {})
    expect(draft.status).toBe('Saved')
    expect(history.undo).toBeUndefined()
    expect(history.redo).toBeUndefined()
    expect(JSON.parse(snapshot.key)).toEqual(content)
    return null
  }
  const stringify = vi.spyOn(JSON, 'stringify')
  try {
    renderToStaticMarkup(<Consumers />)
    expect(stringify.mock.calls.filter(([value]) => value === content)).toHaveLength(1)
  } finally {
    stringify.mockRestore()
  }
})
