import { usePackageInspection } from './usePackageInspection'
import { useEffect, useRef, useState } from 'react'
import { indices, indexReasons, getImage, deleteUpload, productRequest, registerImage, retryProduct, uploadProduct, type Detail, type Item } from '../api/library'
import { isUuid } from '../api/jobs'
import { ApiError, uploadFile } from '../api/platform'
import { formatBytes, formatDateTime, formatDegree } from '../format'
import { TopMasthead } from '../workspace/WorkspaceShell'
import { ProductInspector, ProductStage } from './ProductDetails'
import { libraryLink, newProjectLink } from '../workspace/navigation'
import { BandDisplayControls } from './BandDisplayControls'
import {
  bandDisplayKeys,
  compositeLegend,
  displayCaption,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
  type BandDisplayState,
} from './bandDisplay'
import { Library, Thumbnail, UploadRequirements } from './Library'
import './library.css'

const INDEX_LABELS: Record<string, string> = {
  NDVI: 'Vegetation index (NDVI)',
  NDWI: 'Water index (NDWI)',
  NDMI: 'Vegetation moisture (NDMI)',
  NBR: 'Normalized burn ratio (NBR)',
}

function clampPan(pan: { x: number, y: number }, zoom: number, frame: { width: number, height: number }) {
  const maxX = Math.max(0, frame.width * (zoom - 1) / 2)
  const maxY = Math.max(0, frame.height * (zoom - 1) / 2)
  return {
    x: Math.min(maxX, Math.max(-maxX, pan.x)),
    y: Math.min(maxY, Math.max(-maxY, pan.y)),
  }
}

function remember(hash: string) {
  if (location.hash.startsWith('#/library')) history.replaceState(history.state, '', hash)
}

function transferKey() {
  const key = new URLSearchParams(location.hash.split('?')[1]).get('request')
  return key && isUuid(key) ? key : undefined
}

function PackagePicker({ busy, choose }: { busy: boolean, choose: (file: File) => void }) {
  return <label className="picker compact package-picker">
    <strong>Choose a satellite package</strong>
    <small>Sentinel-2 L2A ZIP or Landsat 8/9 Collection 2 Level-2 TAR</small>
    <input type="file" aria-label="Upload Sentinel-2 ZIP or Landsat TAR" accept=".zip,.tar,application/zip,application/x-tar" disabled={busy}
      onChange={event => {
        const file = event.target.files?.[0]
        event.target.value = ''
        if (file) choose(file)
      }} />
  </label>
}

export default function DataLibraryPage({ initialItemId }: { initialItemId?: string }) {
  const [selected, setSelected] = useState<Detail>()
  const [display, setDisplay] = useState<BandDisplayState>()
  const [uploading, setUploading] = useState(false)
  const [packageFile, setPackageFile] = useState<File>()
  const [recover] = useState(() => typeof location === 'undefined' ? undefined : transferKey())
  const [lastDeletedId, setLastDeletedId] = useState<string>()
  const [deleting, setDeleting] = useState(false)
  const [checking, setChecking] = useState(false)
  const [error, setError] = useState('')
  const [zoom, setZoom] = useState(1)
  const [pan, setPan] = useState({ x: 0, y: 0 })
  const [refreshKey, setRefreshKey] = useState(0)
  const [showUploadForm, setShowUploadForm] = useState(false)
  const fileRef = useRef<HTMLInputElement>(null)
  const frameRef = useRef<HTMLDivElement>(null)
  const dragRef = useRef<{ x: number, y: number, px: number, py: number } | null>(null)
  const abortRef = useRef<AbortController | null>(null)

  useEffect(() => () => abortRef.current?.abort(), [])

  function resetView() {
    setZoom(1)
    setPan({ x: 0, y: 0 })
  }

  function applyZoom(next: number) {
    const clamped = Math.min(8, Math.max(1, next))
    if (clamped <= 1) {
      resetView()
      return
    }
    const rect = frameRef.current?.getBoundingClientRect()
    const scale = clamped / zoom
    setZoom(clamped)
    setPan(prev => rect ? clampPan({ x: prev.x * scale, y: prev.y * scale }, clamped, rect) : { x: 0, y: 0 })
  }

  function updateDisplay(next: BandDisplayState) {
    setDisplay(next)
    if (selected) {
      saveBandDisplay(bandDisplayKeys({ itemId: selected.item.itemId, uploadId: selected.item.uploadId }), next)
    }
  }

  useEffect(() => {
    if (!initialItemId && !recover) return
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    setUploading(false)
    setPackageFile(undefined)
    setChecking(true)
    setError('')
    setSelected(undefined)
    const read = initialItemId ? getImage(initialItemId, controller.signal) : productRequest(recover!, controller.signal)
    read.then(detail => {
      if (controller.signal.aborted) return
      remember(libraryLink(detail.item.itemId))
      setSelected(detail)
      setDisplay(detail.raster
        ? readBandDisplay(bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId }), detail.raster.bandNames)
        : undefined)
      resetView()
    }).catch(cause => {
      if (controller.signal.aborted) return
      if (recover && cause instanceof ApiError && cause.status === 404) {
        setError('No completed transfer found. Select the archive again to retry.')
        setShowUploadForm(true)
      } else setError(cause instanceof Error ? cause.message : 'Could not load image.')
    }).finally(() => {
      if (!controller.signal.aborted) setChecking(false)
    })
    return () => controller.abort()
  }, [initialItemId, recover])

  const pending = selected?.item.inspectionState === 'PENDING' ? selected.item.itemId : undefined
  usePackageInspection(uploading || checking ? undefined : pending, latest => {
    setSelected(latest)
    setRefreshKey(n => n + 1)
  }, setError)

  async function inspect(load: (signal: AbortSignal) => Promise<Detail>, automatic?: AbortSignal) {
    // A delayed auto-selection must not close an upload picker opened after the request began.
    setShowUploadForm(false)
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    setUploading(false)
    setChecking(true)
    setError('')
    const signal = automatic ? AbortSignal.any([controller.signal, automatic]) : controller.signal
    try {
      const detail = await load(signal)
      if (signal.aborted) return
      remember(libraryLink(detail.item.itemId))
      if (detail.item.kind === 'UPLOADED_PRODUCT') setRefreshKey(n => n + 1)
      setSelected(detail)
      setDisplay(detail.raster
        ? readBandDisplay(bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId }), detail.raster.bandNames)
        : undefined)
      resetView()
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error ? cause.message : 'Could not inspect image.')
    } finally {
      if (!controller.signal.aborted) setChecking(false)
    }
  }

  function handleChoose(item: Item, automatic?: AbortSignal) {
    if (uploading) return
    void inspect(signal => item.kind !== 'UPLOADED_PRODUCT' && item.inspectionState === 'ERROR'
      ? registerImage(item.uploadId, signal)
      : getImage(item.itemId, signal), automatic)
  }

  async function handlePackage(file: File) {
    if (!file.size || !/\.(zip|tar)$/i.test(file.name)) {
      setError('Choose a non-empty Sentinel-2 L2A ZIP or Landsat Level-2 TAR.')
      return
    }
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    const key = transferKey() ?? crypto.randomUUID()
    remember('#/library?request=' + key)
    setChecking(false)
    setUploading(true)
    setPackageFile(file)
    setError('')
    try {
      const detail = await uploadProduct(file, key, controller.signal)
      if (controller.signal.aborted) return
      remember(libraryLink(detail.item.itemId))
      setSelected(detail)
      setDisplay(undefined)
      setShowUploadForm(false)
      setRefreshKey(n => n + 1)
      resetView()
    } catch (cause) {
      if (!controller.signal.aborted) {
        if (cause instanceof ApiError && cause.status < 500) remember(libraryLink(selected?.item.itemId))
        setShowUploadForm(true)
        setError(cause instanceof Error ? cause.message : 'Transfer failed. Choose the archive again.')
      }
    } finally {
      if (!controller.signal.aborted) {
        setPackageFile(undefined)
        setUploading(false)
      }
    }
  }

  async function handleFileUpload(file?: File) {
    if (!file) return
    if (!file.size || file.size > 1048576) {
      setError(file.name + ' — Choose a non-empty GeoTIFF up to 1 MB.')
      if (fileRef.current) fileRef.current.value = ''
      return
    }
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    setChecking(false)
    setUploading(true)
    setError('')
    try {
      const uploaded = await uploadFile(file, controller.signal)
      controller.signal.throwIfAborted()
      const detail = await registerImage(uploaded.artifactId, controller.signal)
      if (controller.signal.aborted) return
      remember(libraryLink(detail.item.itemId))
      setSelected(detail)
      setDisplay(detail.raster
        ? readBandDisplay(bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId }), detail.raster.bandNames)
        : undefined)
      resetView()
      setShowUploadForm(false)
      setRefreshKey(n => n + 1)
    } catch (cause) {
      if (!controller.signal.aborted) setError(file.name + ' — ' + (cause instanceof Error ? cause.message : 'Upload failed.') + ' Choose the file again to retry.')
    } finally {
      if (!controller.signal.aborted) {
        setUploading(false)
        if (fileRef.current) fileRef.current.value = ''
      }
    }
  }

  async function removeSelected(detail: Detail) {
    const { itemId, displayName } = detail.item
    if (!window.confirm(`Delete “${displayName}” from Data Library and remove its stored file?`)) return
    abortRef.current?.abort()
    const controller = new AbortController()
    abortRef.current = controller
    setDeleting(true)
    setError('')
    try {
      await deleteUpload(itemId, controller.signal)
      if (controller.signal.aborted) return
      remember(libraryLink())
      setSelected(undefined)
      setDisplay(undefined)
      setLastDeletedId(itemId)
      resetView()
    } catch (cause) {
      if (!controller.signal.aborted) {
        const problem = cause instanceof ApiError && cause.status === 409 ? cause.body : null
        setError(problem && typeof problem === 'object' && 'detail' in problem && typeof problem.detail === 'string'
          ? problem.detail : cause instanceof Error ? cause.message : 'Could not delete upload.')
      }
    } finally {
      if (!controller.signal.aborted) setDeleting(false)
    }
  }

  const raster = selected?.raster
  const spec = raster && display ? previewSpec(display, raster.bandNames) : undefined
  const caption = raster && display ? displayCaption(display, raster.bandNames) : 'First band preview'

  const satellite = selected?.item.kind === 'UPLOADED_PRODUCT'
  const readyItem = raster && !checking && !uploading && selected?.item.inspectionState === 'READY' ? selected.item.itemId : undefined
  return <>
    <TopMasthead active="library" itemId={readyItem} />
    <div className="library-workbench" inert={deleting} aria-busy={deleting}>
      <aside className="library-sidebar" aria-label="Library files">
        <div className="library-sidebar-header">
          <h1>Data Library</h1>
          <button type="button" className="outline" aria-expanded={showUploadForm} disabled={uploading} onClick={() => setShowUploadForm(v => !v)}>
            {showUploadForm ? 'Close upload' : 'Upload'}
          </button>
        </div>
        {showUploadForm && <>
          <PackagePicker busy={uploading} choose={handlePackage} />
          <label className="picker compact">
            <strong>{uploading && !packageFile ? 'Uploading…' : 'Drop or choose a GeoTIFF'}</strong>
            <UploadRequirements />
            <input ref={fileRef} type="file" name="uploadGeotiff" aria-label="Upload GeoTIFF file"
              accept=".tif,.tiff,image/tiff" disabled={uploading}
              onChange={e => void handleFileUpload(e.target.files?.[0])} />
          </label>
        </>}
        {error && <p role="alert">{error}</p>}
        <Library key={lastDeletedId} autoSelect={!initialItemId && !recover && !error && !deleting && !checking && !uploading && !showUploadForm ? handleChoose : undefined}
          choose={handleChoose} selectedId={selected?.item.itemId} refreshKey={refreshKey} />
      </aside>

      <section className={`library-stage${!packageFile && (raster || selected?.product) ? '' : ' empty-mode'}`} aria-label="Image preview">
        {packageFile && <div className="library-stage-card" role="status">
          <h2>Uploading package</h2>
          <p className="mono product-name">{packageFile.name}</p>
          <progress aria-label="Uploading satellite package" />
          <p>Keep this page open until the transfer finishes.</p>
        </div>}
        {!packageFile && !checking && satellite && selected && <ProductStage detail={selected} />}
        {checking && <p role="status">Checking image…</p>}
        {!packageFile && !checking && !satellite && !raster && !showUploadForm && (
          <div className="library-stage-card">
            <h2>Inspect an image</h2>
            <p>Check a satellite package or upload a small GeoTIFF to start a project.</p>
            <PackagePicker busy={uploading} choose={handlePackage} />
            <label className="picker">
              <strong>{uploading ? 'Uploading…' : 'Choose a GeoTIFF file'}</strong>
              <UploadRequirements />
              <input ref={fileRef} type="file" name="heroUpload" aria-label="Choose GeoTIFF file"
                accept=".tif,.tiff,image/tiff" disabled={uploading}
                onChange={e => void handleFileUpload(e.target.files?.[0])} />
            </label>
            {selected?.item.inspectionState === 'UNSUPPORTED' && (
              <p role="alert">Unsupported image. Saved in Data Library. Choose another GeoTIFF to continue.</p>
            )}
          </div>
        )}
        {!packageFile && !checking && !satellite && !raster && showUploadForm && (
          <p>Select a ZIP, TAR or GeoTIFF on the left to inspect it.</p>
        )}
        {!packageFile && !checking && raster && selected && (
          <>
            <div className="library-stage-top">
              <span className="preview-label">Preview</span>
              <span className="mono">{selected.item.displayName}</span>
              <span className="stage-badge">{caption}</span>
            </div>
            <div className="library-grid-wrap">
              <span className="mono coord-tick north">{formatDegree(raster.north, 'N', 'S')}</span>
              <span className="mono coord-tick west side">{formatDegree(raster.west, 'E', 'W')}</span>
              <div ref={frameRef}
                className={`library-stage-frame${zoom > 1 ? ' pannable' : ''}`}
                tabIndex={zoom > 1 ? 0 : undefined}
                aria-label={zoom > 1 ? 'Zoomed image preview. Drag or use arrow keys to pan.' : undefined}
                style={{
                  aspectRatio: `${raster.width} / ${raster.height}`,
                  width: `min(100%, calc((100dvh - 200px) * ${raster.width / raster.height}))`,
                }}
                onPointerDown={event => {
                  if (zoom <= 1 || !event.isPrimary || event.button !== 0) return
                  event.currentTarget.setPointerCapture(event.pointerId)
                  dragRef.current = { x: event.clientX, y: event.clientY, px: pan.x, py: pan.y }
                }}
                onPointerMove={event => {
                  const start = dragRef.current
                  const rect = frameRef.current?.getBoundingClientRect()
                  if (!start || !rect || !event.isPrimary) return
                  setPan(clampPan({ x: start.px + event.clientX - start.x, y: start.py + event.clientY - start.y }, zoom, rect))
                }}
                onPointerUp={() => { dragRef.current = null }}
                onPointerCancel={() => { dragRef.current = null }}
                onKeyDown={event => {
                  if (zoom <= 1) return
                  const rect = frameRef.current?.getBoundingClientRect()
                  if (!rect) return
                  const step = 32
                  const delta = event.key === 'ArrowLeft' ? { x: step, y: 0 }
                    : event.key === 'ArrowRight' ? { x: -step, y: 0 }
                    : event.key === 'ArrowUp' ? { x: 0, y: step }
                    : event.key === 'ArrowDown' ? { x: 0, y: -step }
                    : null
                  if (!delta) return
                  event.preventDefault()
                  setPan(prev => clampPan({ x: prev.x + delta.x, y: prev.y + delta.y }, zoom, rect))
                }}>
                <div style={{
                  width: '100%', height: '100%',
                  transform: `translate(${pan.x}px, ${pan.y}px) scale(${zoom})`,
                  transformOrigin: 'center center',
                }}>
                  <Thumbnail key={selected.item.itemId}
                    item={selected.item} spec={spec} eager
                    width={raster.width} height={raster.height} />
                </div>
              </div>
              <span className="mono coord-tick east side">{formatDegree(raster.east, 'E', 'W')}</span>
              <span className="mono coord-tick south">{formatDegree(raster.south, 'N', 'S')}</span>
            </div>
            <div className="library-stage-bottom">
              <div className="dark-toolbar">
                <button type="button" aria-label="Zoom out" disabled={zoom <= 1} onClick={() => applyZoom(zoom / 2)}>−</button>
                <span className="mono zoom-readout">{zoom}×</span>
                <button type="button" aria-label="Zoom in" disabled={zoom >= 8} onClick={() => applyZoom(zoom * 2)}>+</button>
                <span className="toolbar-sep" aria-hidden="true" />
                <button type="button" onClick={resetView}>Fit</button>
              </div>
              <div className="legend-inline">
                {zoom > 1 && <span>Bounds show full image</span>}
                {display?.mode === 'single' ? (
                  <>
                    <span>Low</span>
                    <i className="legend-bar" style={{ background: 'linear-gradient(to right, #121719, #f2f4f3)' }} aria-hidden="true" />
                    <span>High</span>
                  </>
                ) : (
                  <span>{display ? compositeLegend(display) : 'Per-channel min to max'}</span>
                )}
                <i className="legend-nodata" aria-hidden="true" />
                <span>NoData</span>
              </div>
            </div>
          </>
        )}
      </section>

      <aside className="library-inspector" aria-label="Image details">
        {satellite && selected ? (
          <ProductInspector detail={selected} busy={checking || uploading}
            review={id => void inspect(signal => getImage(id, signal))}
            retry={() => void inspect(signal => retryProduct(selected.item.itemId, signal))} />
        ) : selected ? (
          <>
            <div>
              <h2>{selected.item.inspectionState === 'READY' ? 'Image ready' : selected.item.inspectionState === 'ERROR' ? 'Inspection failed' : 'Unsupported GeoTIFF'}</h2>
              <p>
                {raster
                  ? `North-up WGS 84 GeoTIFF with ${raster.bandNames.length} named bands.`
                  : 'Saved in Data Library. Choose another north-up WGS 84 GeoTIFF with named, uncompressed 16-bit bands.'}
              </p>
            </div>

            <div className="library-cta">
              {readyItem && (
                <a className="action" href={newProjectLink(readyItem)}>
                  Start project with this image
                </a>
              )}
              {selected.item.inspectionState === 'ERROR' && (
                <button type="button" className="primary" onClick={() => handleChoose(selected.item)}>
                  Retry inspection
                </button>
              )}
            </div>

            {raster && display && (
              <div className="inspector-section">
                <BandDisplayControls bands={raster.bandNames} value={display} onChange={updateDisplay} />
              </div>
            )}

            <div className="inspector-section">
              <dl className="meta-grid">
                {raster && <>
                  <dt>Dimensions</dt><dd className="mono">{raster.width} × {raster.height} px</dd>
                  <dt>Projection</dt><dd className="mono">EPSG:{raster.srid}</dd>
                  <dt>Lat bounds</dt><dd className="mono">{formatDegree(raster.south, 'N', 'S')} to {formatDegree(raster.north, 'N', 'S')}</dd>
                  <dt>Lon bounds</dt><dd className="mono">{formatDegree(raster.west, 'E', 'W')} to {formatDegree(raster.east, 'E', 'W')}</dd>
                </>}
                <dt>Size</dt><dd className="mono">{formatBytes(selected.item.sizeBytes)}</dd>
                <dt>Added</dt><dd className="mono">{formatDateTime(selected.item.createdAt)}</dd>
              </dl>
            </div>

            {raster && (
              <div className="inspector-section">
                <h3>Compatible analyses</h3>
                {[...new Set([...indices(selected), ...Object.keys(indexReasons(selected))])].map(code => {
                  const ok = indices(selected).includes(code)
                  const reason = indexReasons(selected)[code]
                  const label = INDEX_LABELS[code] ?? code
                  return (
                    <div key={code}>
                      <div className={`compat-row ${ok ? 'ready' : 'unavailable'}`}>
                        <span>{label}</span>
                        <strong>{ok ? 'Ready' : 'Unavailable'}</strong>
                      </div>
                      {reason && <small>{reason}</small>}
                    </div>
                  )
                })}
              </div>
            )}

          </>
        ) : (
          <div>
            <h2>Image details</h2>
            <p>Select or upload an image to check band availability, geographic extent and analysis compatibility.</p>
          </div>
        )}
        {selected && !checking && !uploading && (
          <div className="inspector-section">
            <dl className="meta-grid"><dt>Current drafts</dt><dd>{selected.projectCount}</dd></dl>
            <small>Initial project selections and past runs can also prevent deletion.</small>
            <button type="button" className="danger" disabled={selected.item.inspectionState === 'PENDING'}
              onClick={() => void removeSelected(selected)}>{deleting ? 'Deleting…' : 'Delete upload'}</button>
          </div>
        )}
      </aside>
    </div>
  </>
}
