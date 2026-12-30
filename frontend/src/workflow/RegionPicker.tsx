import { useEffect, useId, useRef, useState, type CSSProperties, type PointerEvent } from 'react'
import type { Detail, Item } from '../api/library'
import { credit, productName, sceneCode, type Product } from '../api/products'
import { ScenePreview, tileFrame } from './ScenePreview'
import { areaSelection, bounds, square, fullSceneGB, fullTile, type Region } from './region'
import { Outline, PolygonDialog } from './PolygonDialog'
import { vertices } from './polygon'
import './region.css'

type Cell = { column: number, row: number }

const fit = { zoom: 1, left: 0, top: 0 }

function formatDistance(metres: number) {
  const value = metres < 1000 ? metres : metres / 1000
  return value.toLocaleString('en-US', { maximumFractionDigits: 2 }) + (metres < 1000 ? ' m' : ' km')
}

function viewport(zoom: number, left: number, top: number) {
  const clamp = (n: number) => Math.max(0, Math.min(1 - 1 / zoom, n))
  return { zoom, left: clamp(left), top: clamp(top) }
}

export function RegionPicker({ item, product, interactive, later, area, change, disabled, analyses, paired = false, summaryAnalyses }: {
  interactive?: boolean, later?: Detail
  summaryAnalyses?: { metres: number, label: string }[]
  item: Item, product: Product, area: Region, change: (area: Region) => void, disabled?: boolean, analyses: string[], paired?: boolean
}) {
  const [preview, setPreview] = useState<Region>()
  const { grid, second, main, extra, error } = areaSelection(product, analyses, preview ?? area, later?.product)
  const side = grid.metres * Math.min(grid.width, grid.height, 200)
  const distance = side < 1000 ? side + ' m' : (side / 1000) + ' km'
  const message = useId()
  const controls = useId()
  const region = useRef<Region | null>(null)
  const [editing, setEditing] = useState(false)
  const polygon = area.polygon !== undefined
  const full = area.fullScene === true
  const differentCrs = area.epsg !== grid.epsg
  const start = useRef<Cell | null>(null)
  const { width, height, column, row, cells } = main
  const [afterId, setAfterId] = useState<string>()
  const after = later?.product && later.item.itemId === afterId ? later : undefined
  const shown = after?.product ?? product
  const shownItem = after?.item ?? item
  const previewGrid = shown.grids[0]
  const aligned = previewGrid.epsg === grid.epsg
  const tile = tileFrame(aligned ? grid : previewGrid)
  const [view, setView] = useState(fit)
  const [pan, setPan] = useState(false)
  const map = useRef<HTMLDivElement>(null)
  const drag = useRef<{ x: number, y: number, left: number, top: number } | null>(null)
  const frame = {
    west: tile.west + view.left * tile.width, north: tile.north - view.top * tile.height,
    width: tile.width / view.zoom, height: tile.height / view.zoom,
  }
  const panning = view.zoom > 1 && (pan || full || polygon || !aligned)
  const canPan = interactive && view.zoom > 1
  function fitPreview() {
    setView(fit)
    setPan(false)
  }
  function zoomBy(factor: number, x = .5, y = .5) {
    if (start.current || drag.current) return
    setView(old => {
      const zoom = Math.min(32, Math.max(1, old.zoom * factor))
      const shift = 1 / old.zoom - 1 / zoom
      return viewport(zoom, old.left + x * shift, old.top + y * shift)
    })
  }
  useEffect(() => {
    const element = map.current
    if (!element || !interactive) return
    function wheel(event: WheelEvent) {
      if (event.ctrlKey || event.metaKey || !event.deltaY) return
      event.preventDefault()
      const rect = element!.getBoundingClientRect()
      zoomBy(event.deltaY < 0 ? 2 : .5, (event.clientX - rect.left) / rect.width, (event.clientY - rect.top) / rect.height)
    }
    element.addEventListener('wheel', wheel, { passive: false })
    return () => element.removeEventListener('wheel', wheel)
  }, [interactive])
  function rectangle(event: PointerEvent<HTMLDivElement>) {
    const rect = event.currentTarget.getBoundingClientRect()
    const index = (value: number, size: number) => Math.min(size, Math.max(0, Math.round(value * size)))
    const column = index(view.left + (event.clientX - rect.left) / rect.width / view.zoom, grid.width)
    const row = index(view.top + (event.clientY - rect.top) / rect.height / view.zoom, grid.height)
    const origin = start.current
    if (!origin) {
      start.current = { column, row }
      return square(grid, column, row)
    }
    if (origin.column === column || origin.row === row) return square(grid, column, row)
    return {
      epsg: grid.epsg,
      west: grid.transform[0] + Math.min(origin.column, column) * grid.metres,
      east: grid.transform[0] + Math.max(origin.column, column) * grid.metres,
      north: grid.transform[3] - Math.min(origin.row, row) * grid.metres,
      south: grid.transform[3] - Math.max(origin.row, row) * grid.metres,
    }
  }
  return <section className="region-picker" aria-label="Analysis area">
    <div className="region-heading">
      <strong>{productName(shown.productId)}</strong>
      {later?.product ? <div className="mode-switch" role="group" aria-label="Preview date">
        <button type="button" aria-pressed={!after} onClick={() => setAfterId(undefined)}>
          Before · {product.acquiredAt.slice(0, 10)}
        </button>
        <button type="button" aria-pressed={!!after} onClick={() => setAfterId(later.item.itemId)}>
          After · {later.product.acquiredAt.slice(0, 10)}
        </button>
      </div> : <span>{product.acquiredAt.slice(0, 10)}</span>}
      <span>{sceneCode(shown)}</span>
    </div>
    {interactive && <div className="scene-tools" role="group" aria-label="Preview controls">
      <button type="button" aria-label="Zoom out" disabled={view.zoom === 1} onClick={() => zoomBy(.5)}>−</button>
      <span>{view.zoom}×</span>
      <button type="button" aria-label="Zoom in" disabled={view.zoom === 32} onClick={() => zoomBy(2)}>+</button>
      <button type="button" onClick={fitPreview}>Fit</button>
      {!full && !polygon && aligned && <button type="button" aria-pressed={panning} disabled={view.zoom === 1}
        onClick={() => setPan(!pan)}>Pan</button>}
      <small id={controls}>{!aligned ? 'Different projection. Select the area on Before. ' : ''}
        {canPan ? (panning ? 'Drag or use arrow keys to pan.' : 'Shift + drag or use arrow keys to pan.') + ' Press 0 to fit.'
          : 'Zoom in to pan with arrow keys.'}</small>
    </div>}
    <div className="region-viewport" style={{ '--scene-ratio': tile.width / tile.height } as CSSProperties}>
      <div ref={map} className="region-map" data-pan={panning} data-full={full} data-polygon={polygon}
        role={canPan ? 'group' : undefined} tabIndex={canPan ? 0 : undefined}
        aria-label={canPan ? 'Satellite preview · ' + shown.acquiredAt.slice(0, 10) : undefined}
        aria-describedby={canPan ? controls : undefined}
        onKeyDown={event => {
          if (!canPan || event.ctrlKey || event.metaKey || event.altKey || start.current || drag.current) return
          const dx = Number(event.key === 'ArrowRight') - Number(event.key === 'ArrowLeft')
          const dy = Number(event.key === 'ArrowDown') - Number(event.key === 'ArrowUp')
          if (dx || dy) {
            event.preventDefault()
            setView(({ zoom, left, top }) => viewport(zoom, left + dx / (4 * zoom), top + dy / (4 * zoom)))
          } else if (event.key === '0') {
            event.preventDefault()
            fitPreview()
          }
        }}
        onPointerDown={e => {
        if (disabled || !e.isPrimary || e.button !== 0) return
        if (panning || (interactive && e.shiftKey && view.zoom > 1)) {
          e.currentTarget.setPointerCapture(e.pointerId)
          drag.current = { x: e.clientX, y: e.clientY, left: view.left, top: view.top }
          return
        }
        if (full || polygon || !aligned) return
        e.currentTarget.setPointerCapture(e.pointerId)
        setPreview(rectangle(e))
      }} onPointerMove={e => {
        if (drag.current && e.isPrimary) {
          const rect = e.currentTarget.getBoundingClientRect()
          const d = drag.current
          setView(viewport(view.zoom, d.left + (d.x - e.clientX) / rect.width / view.zoom,
            d.top + (d.y - e.clientY) / rect.height / view.zoom))
        }
        if (start.current && e.isPrimary) setPreview(rectangle(e))
      }} onPointerUp={e => {
        if (!e.isPrimary) return
        drag.current = null
        if (!start.current) return
        if (!disabled) change(rectangle(e))
        start.current = null
        setPreview(undefined)
      }} onPointerCancel={() => { drag.current = null; start.current = null; setPreview(undefined) }}>
        <ScenePreview item={shownItem} tile={tileFrame(previewGrid)} view={frame} alt={'Full scene · ' + productName(shown.productId)} />
        {aligned && !differentCrs && polygon && area.polygon && <Outline points={vertices(area.polygon)} view={frame} />}
        {aligned && !polygon && column != null && <span className="region-box" style={{
          left: (column / grid.width - view.left) * view.zoom * 100 + '%',
          top: (row / grid.height - view.top) * view.zoom * 100 + '%',
          width: width / grid.width * view.zoom * 100 + '%', height: height / grid.height * view.zoom * 100 + '%',
        }} />}
      </div>
    </div>
    <div className="region-controls">
      <div className="region-extent">
        <div className="mode-switch" role="group" aria-label="Processing extent">
          <button type="button" disabled={disabled} aria-pressed={!full && !polygon} onClick={() => {
            if (full || polygon) change(region.current?.epsg === grid.epsg ? region.current : square(grid))
          }}>Region</button>
          <button type="button" disabled={disabled} aria-pressed={polygon} aria-haspopup="dialog"
            onClick={() => setEditing(true)}>{polygon ? 'Edit polygon' : 'Polygon'}</button>
          <button type="button" disabled={disabled} aria-pressed={full} onClick={() => {
            if (!full) {
              if (!polygon) region.current = area
              change(fullTile(grid))
            }
          }}>Full scene</button>
        </div>
        {editing && <PolygonDialog item={aligned ? shownItem : item} product={product} analyses={analyses}
          later={later?.product} initial={area}
          previewTile={aligned ? tileFrame(previewGrid) : undefined} initialView={aligned && view.zoom > 1 ? frame : undefined} close={next => {
          setEditing(false)
          if (!next) return
          if (!full && !polygon) region.current = area
          change(next)
        }} />}
        <p>{polygon ? 'One polygon · ' + vertices(area.polygon!).length + ' vertices. Region returns to a rectangle.' : full ?
          'Four indices use about ' + fullSceneGB(product, paired) + ' GB '
          + (paired ? 'for both dates at full overlap.' : 'for one date.') + ' Allow extra temporary space.'
          : 'Click for a ' + distance + ' square, drag a rectangle or edit the UTM bounds in metres.'}</p>
        {differentCrs && !polygon && !full && <button type="button" disabled={disabled}
          onClick={() => change(square(grid))}>Reset rectangle in EPSG:{grid.epsg}</button>}
        {!polygon && <div className="region-fields">{bounds.map(key => <label key={key}>
          {key[0].toUpperCase() + key.slice(1)}
          <input type="number" step="1" disabled={disabled || full || differentCrs} value={area[key]} className="mono"
            aria-invalid={!preview && !!error} aria-describedby={message}
            onChange={e => change({ ...area, [key]: e.target.value === '' ? '' : e.target.valueAsNumber })} />
        </label>)}</div>}
      </div>
      {summaryAnalyses && !error ? <div id={message} className="region-details" role="status">
        <p><strong>{polygon ? 'Polygon bounds' : 'Selected area'}</strong><br />
          Approx. {formatDistance(Number((preview ?? area).east) - Number((preview ?? area).west))} wide ×{' '}
          {formatDistance(Number((preview ?? area).north) - Number((preview ?? area).south))} tall
        </p>
        <table aria-label="Selected grid by resolution">
          <thead><tr><th scope="col">Pixel size</th><th scope="col">Selected grid</th><th scope="col">Analyses</th></tr></thead>
          <tbody>
            {([[grid, main], ...(second && extra ? [[second, extra] as const] : [])] as const).map(([resolution, counts]) =>
              <tr key={resolution.metres}>
                <th scope="row">{resolution.metres} m × {resolution.metres} m</th>
                <td>{counts.width?.toLocaleString('en-US')} {counts.width === 1 ? 'column' : 'columns'} ×{' '}
                  {counts.height?.toLocaleString('en-US')} {counts.height === 1 ? 'row' : 'rows'}
                  {polygon && counts.cells !== undefined &&
                    <small>{counts.cells.toLocaleString('en-US')} selected {counts.cells === 1 ? 'cell' : 'cells'} · {(counts.cells * resolution.metres ** 2 / 10000).toFixed(2)} ha</small>}
                </td>
                <td>{summaryAnalyses.filter(op => op.metres === resolution.metres).map(op => op.label).join(', ') || 'None selected'}</td>
              </tr>)}
          </tbody>
        </table>
        <p><strong>Coordinate system</strong> · WGS 84 / UTM zone {grid.epsg % 100}{grid.epsg >= 32700 ? 'S' : 'N'} (EPSG:{grid.epsg}). Bounds are in metres.</p>
        <small>Cloud and quality masks may reduce the number of pixels used in the analysis.</small>
      </div> : <div id={message} className="region-summary" role="status">
        {error ? <span className="region-error">{error}</span> : polygon && cells
          ? <strong>{cells.toLocaleString('en-US')} {cells === 1 ? 'cell' : 'cells'} · {(cells * grid.metres ** 2 / 10000).toFixed(2)} ha · {grid.metres} m</strong>
          : <strong>{width} × {height} {cells === 1 ? 'cell' : 'cells'} · {grid.metres} m</strong>}
        {!error && extra && <strong>{polygon ? extra.cells?.toLocaleString('en-US') : extra.width + ' × ' + extra.height} {extra.cells === 1 ? 'cell' : 'cells'} · 20 m</strong>}
        <span className="mono">EPSG:{grid.epsg}</span>
      </div>}
      <small>{credit(product)}</small>
    </div>
  </section>
}
