import type { Detail } from '../api/library'
import { libraryLink } from '../workspace/navigation'

const dateLabel = new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC' })

export function DatePair({ first, second, longDate = false, showGridNote = true }: {
  first?: Detail, second?: Detail, longDate?: boolean, showGridNote?: boolean
}) {
  return <div className="date-pair">
    {[first, second].map((item, i) => <div key={i}>
      <strong>{i ? 'After' : 'Before'}</strong>
      {item?.product && <a href={libraryLink(item.item.itemId)} title={item.product.productId}>
        <time dateTime={item.product.acquiredAt}>{longDate ? dateLabel.format(new Date(item.product.acquiredAt))
          : item.product.acquiredAt.slice(0, 10)}</time> · {item.product.productId.split('_')[0]}
      </a>}
    </div>)}
    {showGridNote && <small>Sorted by acquisition date (UTC). Each index uses the shared footprint on the earlier grid.</small>}
  </div>
}
