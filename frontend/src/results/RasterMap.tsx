import { useCallback, useEffect, useId, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import { appendPreviewQuery } from '../api/library'
import { cellSize, largeGrid, rasterValues, type Coordinate, type Metadata, type Raster } from '../api/results'
import { formatDegree, formatNumber } from '../format'
import {
  bandDisplayKeys,
  compositeLegend,
  displayCaption,
  getBandDisplayVersion,
  normalizeBandDisplay,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
  subscribeBandDisplay,
  type BandDisplayState,
} from '../library/bandDisplay'
import { useResource } from '../Resource'
import { ExportMenu, LayerInfo, LayerPanel, type Layer } from './LayerPanel'
import { colorForValue, datedScale, lutGradientCss, renderGridDataUrl, resolveLutScale, type Palette, type ScaleMode } from './lut'
import { qualityUrl } from '../api/quality'
import { ThresholdPanel } from './ThresholdPanel'
import { QualityPanel, QualityReason } from './Quality'
import { PixelInspector } from './PixelInspector'
import { type MapPick, imageBox, layerBox, initialView, moveView, pointAt, supportsPixelGrid, svgPoint } from './selection'
import { ZoomWindow, type DisplayLayer } from './ZoomWindow'
import { pairedProfile } from './inspection'
import { useResultView } from './useResultView'

import { pairChange, type RunLayer } from './runLayers'

function usePreview(url?: string) {
  const ref = useRef<SVGImageElement & { decode?: () => Promise<void> }>(null)
  const [status, setStatus] = useState<{ url?: string, state?: 'loaded' | 'failed' }>({ url })
  if (status.url !== url) setStatus({ url })
  useEffect(() => {
    const image = ref.current
    if (!image || !url || url.startsWith('data:')) return
    let active = true
    // A cached SVG image may have finished loading before the listener ran.
    // Only the current URL can publish its decode result.
    image.decode?.().then(
      () => { if (active) setStatus({ url, state: 'loaded' }) },
      () => { if (active) setStatus({ url, state: 'failed' }) },
    )
    return () => { active = false }
  }, [url])
  return {
    ref, failed: status.state === 'failed', ready: status.state === 'loaded',
    onLoad: () => setStatus({ url, state: 'loaded' }),
    onError: () => setStatus({ url, state: 'failed' }),
  }
}

function MapOverlay({
  failedOriginal,
  displays,
  retry,
  onFailure,
  grayscale,
  bounds,
  url,
  label,
  badge,
  marker,
  select,
  comparisonUrl,
  split,
  onSplitChange,
  opacity,
  showGrid,
  legend,
  toolbarExtra,
  full,
  onToggleFull,
}: {
  failedOriginal?: () => void
  displays: DisplayLayer[]
  retry: () => void
  onFailure: (url?: string) => void
  grayscale: boolean
  bounds: Raster
  url: string
  label: string
  badge: string
  marker?: Coordinate
  select?: (point: MapPick, side: number) => void
  comparisonUrl?: string
  split: number
  onSplitChange: (next: number) => void
  opacity: number
  showGrid: boolean
  legend: React.ReactNode
  toolbarExtra?: React.ReactNode
  full: boolean
  onToggleFull: () => void
}) {
  const gridPattern = useId()
  const mapElement = useRef<SVGSVGElement>(null)
  const press = useRef<{ x: number, y: number, dx: number, dy: number, moved: boolean, split?: boolean } | null>(null)
  const [view, setView] = useState(initialView)
  const { zoom, dx, dy } = view
  const large = largeGrid(bounds) || displays.some(layer => largeGrid(layer.grid))
  const maxZoom = large ? 64 : 16
  const boxes = displays.map(layer => {
    const box = layerBox(layer.grid ?? bounds, bounds)
    return { x: box.x, y: box.y, width: box.w, height: box.h }
  })
  const detail = (src: string, layer: DisplayLayer) => largeGrid(layer.grid ?? bounds) && zoom > 1 &&
    <ZoomWindow key={[zoom, dx, dy, layer.id ?? src].join('/')}
      grid={layer.grid ?? bounds} frame={bounds} view={view} url={src} layer={layer} pattern={`url(#${gridPattern})`} opacity={opacity} />
  const clip = useId()
  const viewport = useId()
  const transform = `translate(${160 + dx} ${120 + dy}) scale(${zoom}) translate(-160 -120)`
  const primary = usePreview(url)
  const secondary = usePreview(comparisonUrl)
  useEffect(() => {
    if (primary.failed) {
      onFailure(url)
      failedOriginal?.()
    } else onFailure(secondary.failed ? comparisonUrl : undefined)
  }, [primary.failed, secondary.failed, failedOriginal, onFailure, url, comparisonUrl])
  const { west, east, south, north, width, height } = bounds
  const frameBox = imageBox(bounds)
  const { x, y, w, h } = frameBox
  const projected = bounds.srid !== 4326
  const tick = (n: number, vertical: boolean) => projected ? n + ' m'
    : vertical ? formatDegree(n, 'N', 'S') : formatDegree(n, 'E', 'W')
  const divider = x + w * split / 100
  function scale(next: number) {
    const clamped = Math.min(maxZoom, Math.max(1, next))
    setView(moveView(bounds, clamped, dx * clamped / zoom, dy * clamped / zoom))
  }
  function updateSplitFromClient(rect: DOMRect, clientX: number) {
    const pt = svgPoint(rect, frameBox, clientX, rect.top)
    const pct = Math.round(Math.max(0, Math.min(100, (pt.x - x) / w * 100)))
    onSplitChange(pct)
  }

  useEffect(() => {
    const svg = mapElement.current
    if (!svg) return
    // Handle taps on pointerup even if the browser suppresses click after a pan.
    // Cancel the synthetic click so it cannot hit the inspector after layout changes.
    const end = (event: TouchEvent) => {
      if (event.cancelable) event.preventDefault()
    }
    svg.addEventListener('touchend', end, { passive: false })
    return () => svg.removeEventListener('touchend', end)
  }, [primary.failed])

  if (primary.failed) {
    if (failedOriginal) return <div className="map-viewport" role="status">Loading another layer…</div>
    return (
      <div className="map-viewport map-unavailable">
        <p role="alert" className="map-error">Preview could not be loaded.</p>
        <button className="outline" onClick={retry}>Retry preview</button>
      </div>
    )
  }

  return (
    <figure className="map-viewport">
      {grayscale && primary.ready && (!comparisonUrl || secondary.ready) && !secondary.failed &&
        <p role="status" className="status-banner warn">Showing grayscale preview (color scale values unavailable).</p>}
      <div className="map-top-strip">
        <span className="stage-badge">{badge}</span>
      </div>

      <div className="map-grid-wrap">
        <span className="mono coord-tick north">{tick(north, true)}</span>
        <span className="mono coord-tick west side">{tick(west, false)}</span>
        <svg ref={mapElement} className="raster-map" viewBox={`${x} ${y} ${w} ${h}`} role={comparisonUrl ? "group" : "img"}
          tabIndex={zoom > 1 ? 0 : undefined}
          aria-label={`${label} ${projected ? 'EPSG:' + bounds.srid : 'WGS 84'} map${zoom > 1 ? '. Use arrow keys to pan or 0 to reset zoom.' : ''}`}
          style={{ touchAction: zoom > 1 ? 'none' : 'pan-y' }}
          onKeyDown={event => {
            if (event.target !== event.currentTarget) return
            const step = 24
            if (event.key === 'ArrowLeft') { event.preventDefault(); setView(moveView(bounds, zoom, dx + step, dy)) }
            else if (event.key === 'ArrowRight') { event.preventDefault(); setView(moveView(bounds, zoom, dx - step, dy)) }
            else if (event.key === 'ArrowUp') { event.preventDefault(); setView(moveView(bounds, zoom, dx, dy + step)) }
            else if (event.key === 'ArrowDown') { event.preventDefault(); setView(moveView(bounds, zoom, dx, dy - step)) }
            else if (event.key === '+' || event.key === '=') { event.preventDefault(); scale(zoom * 2) }
            else if (event.key === '-') { event.preventDefault(); scale(zoom / 2) }
            else if (event.key === '0') { event.preventDefault(); setView(initialView) }
          }}
          onPointerDown={event => {
            if (!event.isPrimary || event.button !== 0) {
              press.current = null
              return
            }
            event.currentTarget.setPointerCapture(event.pointerId)
            if (comparisonUrl && !secondary.failed) {
              const rect = event.currentTarget.getBoundingClientRect()
              const pt = svgPoint(rect, frameBox, event.clientX, event.clientY)
              if (Math.abs(pt.x - divider) <= 10) {
                press.current = { x: event.clientX, y: event.clientY, dx, dy, moved: true, split: true }
                updateSplitFromClient(rect, event.clientX)
                return
              }
            }
            press.current = { x: event.clientX, y: event.clientY, dx, dy, moved: false }
          }}
          onPointerMove={event => {
            const start = press.current
            if (!start || !event.isPrimary) return
            if (start.split) {
              updateSplitFromClient(event.currentTarget.getBoundingClientRect(), event.clientX)
              return
            }
            if (Math.hypot(event.clientX - start.x, event.clientY - start.y) > 5) start.moved = true
            if (!start.moved || zoom === 1) return
            const rect = event.currentTarget.getBoundingClientRect()
            const from = svgPoint(rect, frameBox, start.x, start.y)
            const to = svgPoint(rect, frameBox, event.clientX, event.clientY)
            setView(moveView(bounds, zoom, start.dx + to.x - from.x, start.dy + to.y - from.y))
          }}
          onPointerCancel={() => { press.current = null }}
          onPointerUp={event => {
            const start = press.current
            press.current = null
            if (!start || start.moved || Math.hypot(event.clientX - start.x, event.clientY - start.y) > 5) return
            const cursor = svgPoint(event.currentTarget.getBoundingClientRect(), frameBox, event.clientX, event.clientY)
            const side = comparisonUrl && !secondary.failed && cursor.x < divider ? 0 : 1
            // The clipped second image occupies the left side of the swipe.
            const clicked = side === 0 ? displays[1] : displays[0]
            const point = pointAt(clicked.grid ?? bounds, view, cursor, bounds)
            if (cursor.x < x || cursor.y < y || cursor.x >= x + w || cursor.y >= y + h) return
            if (point) select?.(point, side)
          }}>
          <defs>
            <pattern id={gridPattern} width="10" height="10" patternUnits="userSpaceOnUse"
              patternTransform={largeGrid(bounds) ? 'scale(' + 1 / zoom + ')' : undefined}>
              <rect width="10" height="10" fill="#232e32" />
              <path fill="#38464b" d="M0 0h5v5H0zM5 5h5v5H5z" />
            </pattern>
            <clipPath id={viewport}><rect x={x} y={y} width={w} height={h} /></clipPath>
            <clipPath id={clip}><rect x={x} y={y} width={divider - x} height={h} /></clipPath>
          </defs>
          <g clipPath={`url(#${viewport})`}>
            <g transform={transform}>
              <rect x={x} y={y} width={w} height={h} fill={`url(#${gridPattern})`} />
              <image {...boxes[0]} href={url} preserveAspectRatio="none"
                ref={primary.ref} onLoad={primary.onLoad} onError={primary.onError} className={select ? 'selectable' : undefined}
                opacity={opacity / 100} />
              {detail(url, displays[0])}
            </g>
            {comparisonUrl && !secondary.failed && (
              <g clipPath={`url(#${clip})`} pointerEvents="none">
                <g transform={transform}>
                  <rect x={x} y={y} width={w} height={h} fill={`url(#${gridPattern})`} />
                  <image {...boxes[1]} href={comparisonUrl}
                    preserveAspectRatio="none" ref={secondary.ref} opacity={opacity / 100} onLoad={secondary.onLoad} onError={secondary.onError} />
                  {detail(comparisonUrl, displays[1])}
                </g>
              </g>
            )}
            {comparisonUrl && !secondary.failed && (
              <g className="split-handle" role="slider" tabIndex={0}
                aria-label="Comparison split position" aria-valuemin={0} aria-valuemax={100} aria-valuenow={split}
                onKeyDown={event => {
                  if (event.key === 'ArrowLeft') { event.preventDefault(); onSplitChange(Math.max(0, split - 5)) }
                  else if (event.key === 'ArrowRight') { event.preventDefault(); onSplitChange(Math.min(100, split + 5)) }
                  else if (event.key === 'Home') { event.preventDefault(); onSplitChange(0) }
                  else if (event.key === 'End') { event.preventDefault(); onSplitChange(100) }
                }}>
                <rect x={divider - 8} y={y} width="16"
                  height={h} fill="transparent" />
                <path d={`M${divider} ${y}v${h}`}
                  stroke="#e6b422" strokeWidth="2" pointerEvents="none" />
                <g transform={`translate(${divider} 120)`} pointerEvents="none">
                  <rect x="-10" y="-7" width="20" height="14" rx="3" fill="#e6b422" stroke="#1b2326" />
                  <path d="M-2 -3L-6 0L-2 3M2 -3L6 0L2 3" stroke="#1b2326" strokeWidth="1.5" fill="none" />
                </g>
              </g>
            )}
            <g transform={transform} strokeWidth={1 / zoom} pointerEvents="none" fill="none">
              <rect x={x} y={y} width={w} height={h} stroke="#49575c" />
              {showGrid && Array.from({ length: width - 1 }, (_, i) => (
                <path key={`v-${i}`} d={`M${x + w * (i + 1) / width} ${y}v${h}`} stroke="#1b2326" strokeOpacity=".45" />
              ))}
              {showGrid && Array.from({ length: height - 1 }, (_, i) => (
                <path key={`h-${i}`} d={`M${x} ${y + h * (i + 1) / height}h${w}`} stroke="#1b2326" strokeOpacity=".45" />
              ))}
              {marker && (
                <circle cx={x + w * (marker.longitude - west) / (east - west)}
                  cy={y + h * (north - marker.latitude) / (north - south)}
                  r={5.5 / zoom} stroke="#1b2326" strokeWidth={2 / zoom} fill="#e6b422" />
              )}
            </g>
          </g>
        </svg>
        <span className="mono coord-tick east side">{tick(east, false)}</span>
        <span className="mono coord-tick south">{tick(south, true)}</span>
      </div>

      {secondary.failed && <div className="comparison-error">
        <p role="alert" className="map-error">Comparison preview unavailable.</p>
        <button className="outline" onClick={retry}>Retry preview</button>
      </div>}

      <div className="map-bottom-strip">
        <div className="dark-toolbar">
          <button type="button" aria-label="Zoom out" disabled={zoom <= 1} onClick={() => scale(zoom / 2)}>−</button>
          <span className="mono zoom-readout">{zoom}×</span>
          <button type="button" aria-label="Zoom in" disabled={zoom >= maxZoom} onClick={() => scale(zoom * 2)}>+</button>
          <span className="toolbar-sep" aria-hidden="true" />
          <button type="button" onClick={() => setView(initialView)}>Fit</button>
          {toolbarExtra}
          <span className="toolbar-sep" aria-hidden="true" />
          <button type="button" onClick={onToggleFull}>{full ? 'Exit' : 'Full'}</button>
        </div>
        {legend}
        {zoom > 1 && <span className="legend-inline">Bounds show full image</span>}
      </div>
    </figure>
  )
}

function useDerivedGrid(id: string, enabled: boolean, raster?: Raster | null) {
  const load = useCallback((signal: AbortSignal) => {
    if (!enabled) return Promise.resolve(null)
    // Let a superseded effect cancel before scheduling a costly large-file integrity check.
    return Promise.resolve().then(() => {
      signal.throwIfAborted()
      return rasterValues(id, signal, raster)
    }).then(data => ({ ...data, id }))
  }, [id, enabled, raster])
  const resource = useResource(load, id)
  return {
    retry: resource.retry,
    grid: enabled && resource.result.status === 'ready' && resource.result.data?.id === id ? resource.result.data : null,
    error: enabled && resource.result.status === 'error' ? resource.result.message : undefined,
  }
}

export function RasterMap({
  project, item, label, source, locating, layers: comparisonLayers = [], group = [], choices = [],
  choose, failedOriginal, renderLayerLinks, numericUrl, origin,
}: {
  origin?: { stageId?: string, port?: string, name: string }
  numericUrl?: string
  failedOriginal?: () => void
  renderLayerLinks?: (select: (id: string) => void) => React.ReactNode
  group?: RunLayer[]
  choices?: RunLayer[]
  choose?: (id: string) => void
  project?: string
  item: Metadata
  label: string
  source?: string
  locating?: boolean
  layers?: Layer[]
}) {
  const layers = choose ? group.filter(l => l.item !== item).map(l => ({
    url: l.item.previewUrl!, label: l.label, bandNames: l.item.raster?.bandNames,
    isMultiband: l.item.type !== 'DERIVED_RASTER',
  })) : comparisonLayers
  const [reverse, flip] = useState(false)
  const view = useResultView(item, source, choose ? group.filter(l => l.item.type === 'DERIVED_RASTER')
    .map(l => ({id: l.item.artifactId, label: l.label, source: l.source, grid: l.item.raster ?? undefined})) : undefined)
  const card = useRef<HTMLElement>(null)
  const [full, setFull] = useState(false)
  const [tab, setTab] = useState<'inspect' | 'layers' | 'info'>('inspect')
  const displaySettings = useRef<HTMLDetailsElement>(null)
  const [wide, setWide] = useState(false)
  const [left, openLeft] = useState(true)
  const [right, openRight] = useState(true)
  const [sheet, openSheet] = useState<'layers' | 'inspect' | 'closed'>('closed')
  function settings() {
    if (!choose) return setTab('layers')
    openLeft(true)
    openSheet('layers')
    if (displaySettings.current) displaySettings.current.open = true
  }
  const [visible, show] = useState(true)
  const [opacity, fade] = useState(100)
  const [comparison, setComparison] = useState('')
  const [comparisonDisplay, setComparisonDisplay] = useState<BandDisplayState>()
  const [split, slide] = useState(50)
  const [palette, setPalette] = useState<Palette>('lut')
  const [requestedScale, setScaleMode] = useState<ScaleMode>('fixed')
  const dates = item.raster?.dates
  const scaleMode = dates ? 'fixed' : requestedScale
  const [gridRequested, setShowGrid] = useState(false)
  const gridAvailable = supportsPixelGrid(item.raster)
  const showGrid = gridAvailable && gridRequested
  const [failedUrl, setFailedUrl] = useState<string>()
  const [previewAttempt, setPreviewAttempt] = useState(0)
  const [fullError, setFullError] = useState(false)

  const isDerived = item.type === 'DERIVED_RASTER'
  const primaryBands = item.raster?.bandNames ?? []
  const activeLayer = group.find(layer => layer.item === item)
  const mask = activeLayer?.mask
  const [qualityId, setQualityId] = useState<string>()
  const quality = mask && qualityId === item.artifactId && !comparison ? mask : undefined
  const provenance = quality ? choices.find(layer => layer.item.artifactId === quality.raw) : activeLayer ?? origin
  const projectKeys = bandDisplayKeys({ projectId: project })
  const displayVersionRead = useSyncExternalStore(subscribeBandDisplay, getBandDisplayVersion, getBandDisplayVersion)
  void displayVersionRead
  const [localDisplay, setLocalDisplay] = useState<BandDisplayState>()
  const activeComparison = layers.find(layer => layer.url === comparison)
  const compareBands = activeComparison?.bandNames ?? []
  const readDisplay = (bands: readonly string[]) =>
    projectKeys.length
      ? readBandDisplay(projectKeys, bands)
      : normalizeBandDisplay(localDisplay, bands)
  const primaryDisplay = readDisplay(primaryBands)
  const compareDisplay = normalizeBandDisplay(comparisonDisplay, compareBands)

  function compare(url: string) {
    setQualityId(undefined)
    const layer = layers.find(candidate => candidate.url === url)
    setComparison(url)
    // Snapshot the initial preference so edits on either side stay independent.
    setComparisonDisplay(layer ? readDisplay(layer.bandNames ?? []) : undefined)
  }

  function updateDisplay(next: BandDisplayState) {
    if (projectKeys.length) {
      saveBandDisplay(projectKeys, next)
    } else {
      setLocalDisplay(next)
    }
  }

  useEffect(() => {
    const changed = () => setFull(document.fullscreenElement === card.current)
    document.addEventListener('fullscreenchange', changed)
    return () => document.removeEventListener('fullscreenchange', changed)
  }, [])

  const { grid, error: gridError, retry: retryGrid } = useDerivedGrid(item.artifactId, isDerived, item.raster)
  const lutScale = useMemo(() => dates ? datedScale(dates.role) :
    grid ? resolveLutScale(grid.values, scaleMode, palette) : null, [grid, scaleMode, palette, dates])
  const lutDataUrl = useMemo(
    () => grid ? renderGridDataUrl(grid, palette, scaleMode, lutScale) : undefined,
    [grid, palette, scaleMode, lutScale],
  )

  const primaryUrl = quality ? qualityUrl(quality, 'preview') : isDerived
    ? (lutDataUrl ?? item.previewUrl ?? undefined)
    : item.previewUrl
      ? appendPreviewQuery(item.previewUrl, previewSpec(primaryDisplay, primaryBands))
      : undefined

  const other = group.find(l => l.item.previewUrl === comparison)
  const secondary = useDerivedGrid(other?.item.artifactId ?? '', other?.item.type === 'DERIVED_RASTER', other?.item.raster)
  const otherDates = other?.item.raster?.dates
  const secondaryScale = useMemo(() => otherDates ? datedScale(otherDates.role) : secondary.grid
    ? resolveLutScale(secondary.grid.values, scaleMode, palette) : null, [secondary.grid, scaleMode, palette, otherDates])
  const secondaryUrl = useMemo(() => secondary.grid ? renderGridDataUrl(secondary.grid, palette, scaleMode, secondaryScale) : undefined,
    [secondary.grid, palette, scaleMode, secondaryScale])
  const comparisonUrl = secondaryUrl ?? (activeComparison
    ? activeComparison.isMultiband && compareBands.length >= 2
      ? appendPreviewQuery(activeComparison.url, previewSpec(compareDisplay, compareBands))
      : activeComparison.url
    : undefined)

  if (!item.raster) return null

  function retryPreview() {
    if (gridError) retryGrid()
    if (secondary.error) secondary.retry()
    setFailedUrl(undefined)
    setPreviewAttempt(attempt => attempt + 1)
  }

  const hasLut = isDerived && !quality && !!lutDataUrl
  const hasMultibandLayer = layers.some(layer => layer.isMultiband && (layer.bandNames?.length ?? 0) >= 2)
  const bandName = grid?.band.replace(/^delta/, 'Δ') ?? label
  const badge = quality ? quality.index + (cellSize(item.raster) === 30 ? ' quality · QA 30 m' : ' quality · SCL 20 m') : other ? (reverse ? label + ' / ' + other.label : other.label + ' / ' + label) : activeComparison
    ? activeComparison.isMultiband && compareBands.length >= 2
      ? `Left: ${activeComparison.label} (${displayCaption(compareDisplay, compareBands)}), Right: ${label}`
      : `Left: ${activeComparison.label} / Right: ${label}`
    : hasLut
      ? `${bandName} (${palette === 'gray' ? 'grayscale' : scaleMode === 'fixed' ? 'fixed LUT' : 'auto zero-anchored LUT'})`
      : !isDerived && primaryBands.length >= 2
        ? displayCaption(primaryDisplay, primaryBands)
        : 'Single-band stretch'

  const valueSwatch = hasLut && view.pixel
    ? colorForValue(view.pixel.value, bandName, palette, lutScale)
    : null

  const commonScale = dates && otherDates && dates.role !== 'difference' && otherDates.role !== 'difference'
    && grid && secondary.grid?.band === grid.band
  const legend = quality ? <span className="legend-inline">Quality classes · see Layers for cell counts</span> : (
    <div className="legend-inline">
      {other && <span>{commonScale ? 'Both dates · ' + bandName : (reverse ? 'Left · ' : 'Right · ') + label}</span>}
      {!other && dates?.role === 'difference' && <span>{dates.order.replace(' - ', ' − ')}</span>}
      {hasLut && !lutScale ? <span>No valid display values</span> : hasLut && lutScale ? (
        <>
          <span className="mono">{scaleMode === 'fixed' ? '−' + Math.abs(lutScale.min) : formatNumber(lutScale.min, 2)}</span>
          <span className="legend-bar-wrap">
            <i className="legend-bar" style={{ background: lutGradientCss(bandName, palette, lutScale.tMin, lutScale.tMax) }} aria-hidden="true" />
            {lutScale.zeroPct !== null && (
              <i className="legend-zero-tick" style={{ left: `${lutScale.zeroPct}%` }} title="0 threshold" aria-hidden="true" />
            )}
          </span>
          <span className="mono">{scaleMode === 'fixed' ? '+' + lutScale.max : formatNumber(lutScale.max, 2)}</span>
        </>
      ) : !isDerived && primaryDisplay.mode === 'composite' && primaryBands.length >= 2 ? (
        <span>{compositeLegend(primaryDisplay)}</span>
      ) : (
        <>
          <span>Low</span>
          <i className="legend-bar" style={{ background: 'linear-gradient(to right, #121719, #f2f4f3)' }} aria-hidden="true" />
          <span>High</span>
        </>
      )}
      {other && !commonScale && secondary.grid && secondaryScale && <>
        <span>{reverse ? 'Right' : 'Left'} · {other.label}</span>
        <span className="mono">{formatNumber(secondaryScale.min, 2)}</span>
        <i className="legend-bar" style={{ background: lutGradientCss(secondary.grid.band, palette,
          secondaryScale.tMin, secondaryScale.tMax) }} aria-hidden="true" />
        <span className="mono">{formatNumber(secondaryScale.max, 2)}</span>
      </>}
      <i className="legend-nodata" aria-hidden="true" />
      <span>NoData</span>
    </div>
  )

  const layersActionLabel = !isDerived && primaryBands.length >= 2
    ? 'Band display & compare'
    : hasMultibandLayer
      ? 'Bands & compare'
      : 'Compare & LUT settings'

  const toolbarExtra = (hasLut || activeComparison || (!isDerived && primaryBands.length >= 2)) ? (
    <>
      {hasLut && (
        <>
          <span className="toolbar-sep" aria-hidden="true" />
          <button type="button" disabled={!!dates} aria-pressed={scaleMode === 'auto'}
            title={dates ? 'Date comparisons use a fixed scale' : scaleMode === 'fixed'
              ? palette === 'gray' ? 'Switch to the display minimum and maximum' : 'Switch to zero-anchored auto scale'
              : 'Switch to fixed -1 to +1 scale'}
            onClick={() => setScaleMode(s => s === 'fixed' ? 'auto' : 'fixed')}>
            {scaleMode === 'fixed' ? 'Fixed' : 'Auto'}
          </button>
          <button type="button" aria-pressed={palette === 'lut'}
            title={palette === 'lut' ? 'Switch to grayscale palette' : 'Switch to scientific LUT palette'}
            onClick={() => setPalette(p => p === 'lut' ? 'gray' : 'lut')}>
            {palette === 'lut' ? 'LUT' : 'Gray'}
          </button>
        </>
      )}
      {((!isDerived && primaryBands.length >= 2) || activeComparison?.isMultiband) && (
        <>
          <span className="toolbar-sep" aria-hidden="true" />
          <button type="button" onClick={settings}>Bands</button>
        </>
      )}
      {activeComparison && (
        <>
          <span className="toolbar-sep" aria-hidden="true" />
          <button type="button" onClick={() => compare('')}>Stop compare</button>
        </>
      )}
    </>
  ) : undefined

  const pair: [string,string] = reverse ? [item.artifactId, other?.item.artifactId ?? ''] : [other?.item.artifactId ?? '',item.artifactId]
  function selectSide(side: number, id: string) {
    const next = pairChange(pair, side, id)
    choose?.(id)
    flip(side === 0)
    // Switching the active side must not reset either layer's band choices.
    if (id === other?.item.artifactId && activeComparison?.isMultiband) updateDisplay(compareDisplay)
    if (next[1-side] === item.artifactId) {
      setComparison(item.previewUrl ?? '')
      setComparisonDisplay(primaryDisplay)
    }
  }
  const panel = (
            <LayerPanel dateRole={dates?.role} scale={lutScale} band={bandName} label={label} isDerived={isDerived} hasLut={hasLut}
              palette={palette} setPalette={setPalette} scaleMode={scaleMode} setScaleMode={setScaleMode}
              primaryBands={primaryBands} primaryDisplay={primaryDisplay} setPrimaryDisplay={updateDisplay}
              layers={layers} visible={visible} show={show} opacity={opacity} fade={fade}
              comparison={comparison} compare={compare} split={split} slide={slide}
              compareLabel={activeComparison?.label} compareBands={compareBands}
              compareDisplay={compareDisplay} setCompareDisplay={setComparisonDisplay}
              gridAvailable={gridAvailable} showGrid={showGrid} setShowGrid={setShowGrid} />
  )
  async function toggleFullscreen() {
    try {
      if (full) await document.exitFullscreen()
      else await card.current?.requestFullscreen()
    } catch {
      setFullError(true)
    }
  }

  const displays: DisplayLayer[] = [
    { grid: item.raster, id: isDerived && !quality ? item.artifactId : undefined, scale: lutScale, palette, scaleMode },
    { grid: other?.item.raster ?? undefined, id: other?.item.type === 'DERIVED_RASTER' ? other.item.artifactId : undefined,
      scale: secondaryScale, palette, scaleMode },
  ]
  function selectLayer(id: string) {
    setQualityId(undefined)
    choose?.(id)
  }
  const thresholdReports = !quality && activeLayer?.thresholds?.map(entry =>
    <ThresholdPanel key={entry.id} name={entry.name} report={entry.report} />)
  const workbench = (
    <article className={choose ? 'raster-workbench run-map' : 'raster-workbench'}
      data-dated={!!activeLayer?.pair} data-wide={wide} data-left={left} data-right={right} data-sheet={sheet} ref={card} aria-label={`${label} layer workbench`}>
      {choose && <aside className="layer-rail" aria-label="Layers">
        <h3>Layers</h3>
        {dates && thresholdReports}
        {(other ? group.filter(layer => pair.includes(layer.item.artifactId)) : choices).map(layer => <button key={layer.item.artifactId}
          aria-pressed={!quality && layer.item.artifactId === item.artifactId}
          onClick={() => other ? selectSide(pair.indexOf(layer.item.artifactId), layer.item.artifactId) : selectLayer(layer.item.artifactId)}>
          <i className="layer-color" aria-hidden="true" data-band={layer.item.type === 'DERIVED_RASTER'
            ? layer.item.raster?.bandNames?.[0]?.toUpperCase() : layer.item.type} />
          {layer.label}
          {!!layer.thresholds?.length && <span className="area-indicator">Area</span>}
        </button>)}
        {!dates && thresholdReports}
        {activeLayer?.reports.map(id => <h4 key={id}>Summary · {id}</h4>)}
        {mask && !other && <QualityPanel mask={mask} active={!!quality}
          spacing={(item.raster.east - item.raster.west) / item.raster.width}
          toggle={() => {
            setQualityId(quality ? undefined : item.artifactId)
            show(true)
            fade(100)
          }} />}
        <LayerInfo key={item.artifactId} item={item} hidden={!!quality} />
        {!quality && <details ref={displaySettings}><summary>Display settings</summary>{panel}</details>}
      </aside>}
      <div className="raster-stage-col">
        {choose && <div className="compare-controls">
          <button className="panel-width" aria-pressed={wide} onClick={() => setWide(!wide)}>
            {wide ? 'Compact panels' : 'Wider panels'}
          </button>
          <button aria-label="Layers" onClick={() => {
            if (window.matchMedia('(min-width: 901px)').matches) openLeft(!left)
            openSheet(sheet === 'layers' ? 'closed' : 'layers')
          }}>Layers</button>
          {!other && <select name="resultLayer" aria-label="Result" value={item.artifactId} onChange={e => selectLayer(e.target.value)}>
            {choices.map(l => <option key={l.item.artifactId} value={l.item.artifactId}>{l.label}</option>)}
          </select>}
          <button disabled={!layers.length} aria-pressed={!!other} onClick={() => {
            flip(item.type === 'SOURCE_RASTER')
            compare(other ? '' : layers[0]?.url ?? '')
          }}>Compare</button>
          {!layers.length && <small>Two previews of the same area are required.</small>}
          {other && <>
            {pair.map((id,i) => <select key={i} title={group.find(l => l.item.artifactId === id)?.label} aria-label={i ? 'Right layer' : 'Left layer'} value={id}
              onChange={e => selectSide(i,e.target.value)}>
              {group.map(l => <option key={l.item.artifactId} value={l.item.artifactId}>
                {l.item.raster?.dates ? l.label.replace(/ · (Before|After) .*/, ' · $1').replace(/ · (after|before) − .*/, '') : l.label}
              </option>)}
            </select>)}
            <button onClick={() => flip(!reverse)}>Swap</button>
          </>}
          <button aria-label="Inspector" onClick={() => {
            if (window.matchMedia('(min-width: 901px)').matches) openRight(!right)
            openSheet(sheet === 'inspect' ? 'closed' : 'inspect')
          }}>Inspector</button>
        </div>}
        {fullError && <p role="alert" className="status-banner error">Full screen unavailable in this browser.</p>}
        {primaryUrl ? (
          <MapOverlay key={previewAttempt} displays={reverse && comparisonUrl ? displays.toReversed() : displays} retry={retryPreview} onFailure={setFailedUrl}
            grayscale={!quality && (!!gridError || !!secondary.error)} failedOriginal={!other && item.type === 'SOURCE_RASTER' ? failedOriginal : undefined} bounds={item.raster} url={reverse && comparisonUrl || primaryUrl} label={quality ? 'Quality' : label} badge={badge}
            marker={view.profile && item.raster.srid !== 4326 ? {
              longitude: item.raster.west + (view.profile.pixel.column + .5) * cellSize(item.raster),
              latitude: item.raster.north - (view.profile.pixel.row + .5) * cellSize(item.raster),
            } : view.profile?.coordinate}
            comparisonUrl={reverse && comparisonUrl ? primaryUrl : comparisonUrl} split={split} onSplitChange={slide} opacity={visible ? opacity : 0}
            showGrid={showGrid} legend={legend} toolbarExtra={toolbarExtra}
            full={full} onToggleFull={() => void toggleFullscreen()}
            select={source && visible && opacity > 0 ? (point, side) => {
              if (other && pair[side] !== item.artifactId) selectSide(side, pair[side])
              openSheet('inspect')
              openRight(true)
              setTab('inspect')
              const clicked = other && pair[side] !== item.artifactId ? other : activeLayer
              view.select(point, clicked?.source, clicked?.item.raster ?? undefined)
            } : undefined} />
        ) : (
          <div className="map-viewport"><p className="map-error">Preview unavailable.</p></div>
        )}
      </div>

      {choose && <div className="map-export">
        <ExportMenu item={item} profile={activeLayer?.pair ? pairedProfile(activeLayer.pair, view.profiles) : view.profile} numericUrl={quality ? undefined : numericUrl}
          previewUrl={primaryUrl === failedUrl ? null : primaryUrl} label={quality ? quality.index + ' quality' : label} />
      </div>}
      <aside className="raster-dock" aria-label="Layer inspector">
        <div className="dock-header">
          {choose && <strong>Inspector</strong>}
          <h3>{quality ? quality.index + ' quality' : label}</h3>
          {!choose && <ExportMenu item={item} profile={view.profile} numericUrl={numericUrl} previewUrl={primaryUrl} label={label} />}
        </div>
        {!choose && <div className="dock-tabs" role="tablist" aria-label="Inspector sections">
          {(['inspect', 'layers', 'info'] as const).map(id => (
            <button type="button" key={id} role="tab" aria-selected={tab === id} onClick={() => setTab(id)}>
              {id[0].toUpperCase() + id.slice(1)}
            </button>
          ))}
        </div>}
        <div className="dock-body">
          <details className="layer-details">
            <summary>Layer details</summary>
            <dl className="meta-grid">
              {provenance?.stageId && <><dt>Source stage</dt><dd>{provenance.stageId}</dd></>}
              {provenance?.port && <><dt>Output port</dt><dd>{provenance.port}</dd></>}
              {provenance && <><dt>Output name</dt><dd>{provenance.name}</dd></>}
              <dt>{quality ? 'Source artifact ID' : 'Artifact ID'}</dt><dd><code>{quality?.raw ?? item.artifactId}</code></dd>
            </dl>
          </details>
          {dates && <section className="acquisition-note">
            <strong>{dates.before} → {dates.after}</strong>
            {dates.role === 'difference' && <>
              <p>{dates.order === 'before - after' ? 'Before − after' : 'After − before'} · {item.jointValid?.toLocaleString('en-US')} shared valid cells</p>
              {item.jointValid === 0 && <p role="status">No jointly valid cells. Check both quality masks and missing or zero-denominator samples. The threshold percentage is undefined.</p>}
            </>}
            <details><summary>Source products</summary>
              <p>Before · {dates.beforeProduct}</p>
              <p>After · {dates.afterProduct}</p>
              <small>Season and acquisition conditions can affect change. The difference alone cannot establish cause or severity.</small>
            </details>
          </section>}
          {mask && view.profile && <QualityReason mask={mask} {...view.profile.pixel}
            key={[mask.raw, mask.index, view.profile.pixel.column, view.profile.pixel.row].join('/')} />}
          {(choose || tab === 'inspect') && (
            <PixelInspector pair={activeLayer?.pair} trios={group.flatMap(l => l.trio ? [l.trio] : [])}
              item={item} source={source} locating={locating} view={view} valueSwatch={valueSwatch}
              onOpenLayers={quality ? undefined : settings} layersActionLabel={layersActionLabel} />
          )}
          {tab === 'layers' && (
            panel
          )}
          {tab === 'info' && <LayerInfo item={item} />}
        </div>
      </aside>
    </article>
  )
  if (!choose || !renderLayerLinks) return workbench
  return <>
    {renderLayerLinks(id => {
      compare('')
      choose(id)
    })}
    {workbench}
  </>
}
