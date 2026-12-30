import { useId, useLayoutEffect, useRef, useState } from 'react'
import type { Source } from './useSources'
import { RegionPicker } from './RegionPicker'
import { areaSelection, selectedGrids, square, type Region } from './region'

// Keep uncommitted edits local. Applying replaces the reader parameters in one history entry.
export function AdvancedArea({ source, later, analyses, initial, paired, close }: {
  source: Source, later?: Source, analyses: string[], initial?: Region, paired: boolean, close: (area?: Region) => void
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const title = useId()
  const { image } = source
  const failure = source.error ? source : later?.error ? later : undefined
  const [edit, change] = useState(initial)
  const grid = image?.product ? selectedGrids(image.product, analyses)[0] : undefined
  const area = edit ?? (grid && square(grid))
  const valid = image?.product && area && (!later || later.image?.product)
    && !areaSelection(image.product, analyses, area, later?.image?.product).error
  useLayoutEffect(() => {
    const element = dialog.current!
    element.showModal()
    return () => element.close()
  }, [])
  return <dialog ref={dialog} aria-labelledby={title} className="area-dialog" onCancel={event => {
    event.preventDefault()
    close()
  }}>
    <h2 id={title}>Edit analysis area</h2>
    {(source.loading || later?.loading) && <p role="status">Loading product…</p>}
    {failure && <p role="alert">{failure.error} <button type="button" onClick={failure.retry}>Retry</button></p>}
    {area && image?.product && <section>
      <RegionPicker area={area} item={image.item} product={image.product} paired={paired}
        later={later?.image} analyses={analyses} change={change} />
    </section>}
    <div className="polygon-actions">
      <button type="button" onClick={() => close()}>Cancel</button>
      <button type="button" className="primary" disabled={!valid}
        onClick={() => close(area)}>Apply area</button>
    </div>
  </dialog>
}
