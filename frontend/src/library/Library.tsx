import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { listImages, listSecondDates, type Detail, previewUrl, type BandPreviewSpec, type Item } from '../api/library'
import { productName, productStatus } from '../api/products'
import { formatBytes, formatDateTime, formatPackageSize } from '../format'
import { Resource, useResource } from '../Resource'
import './library.css'

export function UploadRequirements() {
  return <small>Up to 1 MB · North-up WGS 84 GeoTIFF with named, uncompressed 16-bit bands</small>
}

export function Thumbnail({ item, spec, eager = false, width, height, alt = '' }: {
  item: Item
  spec?: BandPreviewSpec
  eager?: boolean
  width?: number
  height?: number
  alt?: string
}) {
  const url = previewUrl(item.itemId, spec) + (!spec && !eager ? '?thumbnail=true' : '')
  const [failedUrl, setFailedUrl] = useState<string>()
  if (item.inspectionState !== 'READY' || failedUrl === url) {
    return <span className="no-thumb">No preview</span>
  }
  return (
    <img src={url} alt={alt} width={width} height={height}
      loading={eager ? 'eager' : 'lazy'}
      onError={() => setFailedUrl(url)} />
  )
}

export function ImageLabel({ item }: { item: Item }) {
  return (
    <span className="image-label">
      <strong>{item.displayName}</strong>
      {item.kind === 'UPLOADED_PRODUCT'
        ? <small>{item.acquiredAt ? `${productName(item.productId)} · ${item.acquiredAt.slice(0, 10)}` : 'Satellite package'} · {formatPackageSize(item.sizeBytes)}</small>
        : <small className="mono">{formatDateTime(item.createdAt)}, {formatBytes(item.sizeBytes)}</small>}
    </span>
  )
}

export function Library({ choose, autoSelect, selectedId, firstDate, picker = false, refreshKey = 0 }: {
  choose: (item: Item) => void
  autoSelect?: (item: Item, signal: AbortSignal) => void
  selectedId?: string
  firstDate?: Detail
  picker?: boolean
  refreshKey?: number
}) {
  const [query, setQuery] = useState('')
  const [band, setBand] = useState('')
  const [pages, setPages] = useState<string[]>([])
  const cursor = pages.at(-1)
  const [poll, setPoll] = useState(0)
  const load = useCallback((signal: AbortSignal) => {
    const filters = { q: query, band, limit: '10', ...(cursor ? { cursor } : {}) }
    return firstDate ? listSecondDates(firstDate, filters, signal) : listImages(filters, signal)
  }, [firstDate, query, band, cursor, refreshKey, poll])
  const key = JSON.stringify([firstDate?.item.itemId, query, band, cursor])
  const page = useResource(load, key)
  const waiting = page.result.status === 'ready'
    && page.result.data.items.some(item => item.inspectionState === 'PENDING' && item.itemId !== selectedId)
  useEffect(() => {
    if (!waiting) return
    const timer = setTimeout(() => setPoll(n => n + 1), 2000)
    return () => clearTimeout(timer)
  }, [waiting, page.result])
  const first = page.result.status === 'ready' ? page.result.data.items.find(item => item.inspectionState === 'READY') : undefined
  const automatic = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => automatic.current?.abort(), [key])
  useEffect(() => {
    if (!first || !autoSelect || selectedId || cursor || query || band) return
    automatic.current?.abort()
    automatic.current = new AbortController()
    autoSelect(first, automatic.current.signal)
  }, [first, autoSelect, selectedId, cursor, query, band])
  return (
    <div className="library">
      <label>
        Find an image
        <input type="search" name="librarySearch" autoComplete="off" placeholder="Search files…"
          value={query} onChange={e => { setQuery(e.target.value); setPages([]) }} />
      </label>
      <label>
        Band
        <select name="libraryBand" value={band} onChange={e => { setBand(e.target.value); setPages([]) }}>
          <option value="">All bands</option>
          {['blue', 'green', 'red', 'NIR', 'B02', 'B03', 'B04', 'B05', 'B06', 'B07', 'B08', 'B8A', 'B11', 'B12', 'SCL', 'B01', 'B09',
            'SR_B1', 'SR_B2', 'SR_B3', 'SR_B4', 'SR_B5', 'SR_B6', 'SR_B7', 'QA_PIXEL', 'QA_RADSAT'].map(name => <option key={name} value={name}>{name}</option>)}
        </select>
      </label>
      <Resource label="images" {...page}>
        {({ items, nextCursor }) => (
          <div className="image-list">
            {!items.length && (
              <p role="status">{firstDate ? 'No compatible acquisitions match. Choose another date with overlapping coverage.' : query || band ? 'No matching images.' : 'No images in Data Library yet.'}</p>
            )}
            {items.map(item => (
              <button type="button" key={item.itemId} className="image-row"
                aria-current={selectedId === item.itemId ? 'true' : undefined}
                disabled={picker && item.inspectionState === 'PENDING'}
                onClick={() => choose(item)}>
                <Thumbnail item={item} width={56} height={44} />
                <span>
                  <ImageLabel item={item} />
                  {item.kind === 'UPLOADED_PRODUCT' ? (
                    <small className="package-state">{productStatus(item)}{picker && item.inspectionState === 'READY' ? ' · ' + productName(item.productId) : ''}</small>
                  ) : item.inspectionState !== 'READY' && (
                    <small>{item.inspectionState === 'ERROR' ? 'Retry inspection' : 'Unsupported GeoTIFF'}</small>
                  )}
                </span>
              </button>
            ))}
            {(pages.length > 0 || nextCursor) && (
              <div className="pagination-bar">
                {pages.length > 0 && <button type="button" className="outline" onClick={() => setPages(pages.slice(0, -1))}>Previous</button>}
                {nextCursor && <button type="button" className="outline" onClick={() => setPages([...pages, nextCursor])}>Next page</button>}
              </div>
            )}
          </div>
        )}
      </Resource>
    </div>
  )
}
