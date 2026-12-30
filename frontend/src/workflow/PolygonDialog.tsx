import { useId, useLayoutEffect, useMemo, useRef, useState, type PointerEvent } from 'react'
import type { Item } from '../api/library'
import type { Product, ProductGrid } from '../api/products'
import { ScenePreview, type Frame } from './ScenePreview'
import { envelope, vertices, vertexLimit, type Vertex } from './polygon'
import { areaSelection, selectedGrids, type Region } from './region'

function frame(grid: ProductGrid, points: Vertex[]): Frame {
  const width = grid.width * grid.metres
  const height = grid.height * grid.metres
  const [x, , , y] = grid.transform
  if (!points.length) return { west: x, north: y, width, height }
  const { west, east, north, south } = envelope(points)
  const scale = Math.min(1, Math.max(Math.max(100, east-west)/width, Math.max(100, north-south)/height)*1.3)
  const w = width * scale, h = height * scale
  return {
    west: Math.max(x, Math.min(x+width-w, (west+east-w)/2)),
    north: Math.min(y, Math.max(y-height+h, (south+north+h)/2)),
    width: w, height: h,
  }
}

export function Outline({ points, view, editable = false }: { points: Vertex[], view: Frame, editable?: boolean }) {
  const xy = points.map(p => ({ x: 500*(p.x-view.west)/view.width, y: 500*(view.north-p.y)/view.height }))
  return <svg aria-hidden="true" className="polygon-outline" viewBox="0 0 500 500" preserveAspectRatio="none">
    <polygon points={xy.map(p => p.x + ',' + p.y).join(' ')} />
    {editable && xy.map(({x,y}, i) => <g key={i} transform={`translate(${x} ${y})`}>
      <circle r="10" data-index={i} />
      <text textAnchor="middle" y="4">{i+1}</text>
    </g>)}
  </svg>
}

export function PolygonDialog({ item, product, analyses, later, initial, close, previewTile, initialView }: {
  previewTile?: Frame, initialView?: Frame
  item: Item, product: Product, analyses: string[], later?: Product | null, initial: Region, close: (area?: Region) => void
}) {
  const [grid] = selectedGrids(product, analyses)
  const title = useId(), hint = useId(), feedback = useId()
  const dialog = useRef<HTMLDialogElement>(null)
  const input = useRef<HTMLTextAreaElement>(null)
  const differentCrs = initial.epsg !== grid.epsg
  // The same metre coordinates can be valid in different UTM zones.
  const [text, setText] = useState(() => differentCrs ? '' : initial.polygon?.replaceAll(',', '\n') ?? '')
  const [history, setHistory] = useState<string[]>([])
  const encoded = text.trim().split('\n').map(line => line.trim().replace(/\s+/g, ' ')).join(',')
  const points = useMemo(() => vertices(encoded), [encoded])
  const area = useMemo(() => ({ epsg: grid.epsg, ...envelope(points), polygon: encoded }), [points, grid, encoded])
  const checked = useMemo(() => points.length ? areaSelection(product, analyses, area, later) : undefined,
    [product, analyses, area, points, later])
  const result = checked?.main
  const error = checked?.error ?? (!points.length && encoded ? 'Use two whole numbers on each line.' : undefined)
  const tile = frame(grid, [])
  const [view, setView] = useState(() => initialView ?? frame(grid, points))
  const drag = useRef<{ index: number, before: string } | null>(null)
  useLayoutEffect(() => {
    const element = dialog.current!
    element.showModal()
    input.current?.focus()
    return () => element.close()
  }, [])

  function record(value: string) {
    setHistory(old => [...old.slice(-127), value])
  }
  function update(value: string) {
    record(text)
    setText(value)
  }
  function undo() {
    if (!history.length) return
    setText(history.at(-1)!)
    setHistory(history.slice(0,-1))
  }
  function point(event: PointerEvent<HTMLDivElement>) {
    const rect = event.currentTarget.getBoundingClientRect()
    const clamp = (n: number) => Math.max(0, Math.min(1, n))
    const east = view.west + clamp((event.clientX-rect.left)/rect.width)*view.width
    const north = view.north - clamp((event.clientY-rect.top)/rect.height)*view.height
    return Math.round(east) + ' ' + Math.round(north)
  }

  return <dialog className="polygon-dialog" ref={dialog} aria-labelledby={title} onCancel={e => {
    e.preventDefault()
    e.stopPropagation()
    close()
  }}>
    <div className="dialog-heading"><h2 id={title}>Edit polygon</h2><span className="mono">EPSG:{grid.epsg}</span></div>
    <div className="polygon-body">
      <div>
        <div className="polygon-canvas" style={{ aspectRatio: grid.width / grid.height }} onPointerDown={e => {
          if (!e.isPrimary || e.button !== 0 || (encoded && !points.length)) return
          const index = (e.target as Element).getAttribute('data-index')
          if (index === null && points.length >= vertexLimit) return
          e.currentTarget.setPointerCapture(e.pointerId)
          drag.current = { index: index === null ? points.length : Number(index), before: text }
          if (index === null) setText((encoded ? encoded.replaceAll(',', '\n') + '\n' : '') + point(e))
        }} onPointerMove={e => {
          if (!drag.current || !e.isPrimary) return
          const lines = encoded.split(',')
          lines[drag.current.index] = point(e)
          setText(lines.join('\n'))
        }} onPointerUp={e => {
          if (drag.current && e.isPrimary) {
            if (text !== drag.current.before) record(drag.current.before)
            drag.current = null
          }
        }} onPointerCancel={() => {
          if (drag.current) setText(drag.current.before)
          drag.current = null
        }}>
          <ScenePreview item={item} tile={previewTile ?? tile} view={view} alt="Satellite selection preview" />
          <Outline points={points} view={view} editable />
        </div>
        <div className="polygon-tools">
          <button type="button" onClick={() => setView(tile)}>Show tile</button>
          <button type="button" disabled={!points.length} onClick={() => setView(frame(grid,points))}>Fit polygon</button>
          <span>{points.length} / {vertexLimit} vertices</span>
        </div>
      </div>
      <div className="polygon-fields">
        <p id={hint}>{differentCrs && <>The saved area uses EPSG:{initial.epsg}. Draw a new polygon in EPSG:{grid.epsg} or cancel to keep the original. </>}
          Click the map to add vertices and drag to move them. Or enter one pair per line in metres. The last edge closes automatically.</p>
        <label>Easting and northing
          <textarea ref={input} className="mono" rows={8} spellCheck={false} value={text} maxLength={vertexLimit * 20}
            aria-describedby={hint + ' ' + feedback} aria-invalid={!!error}
            placeholder={'Easting Northing\n467320 4242420'} onChange={e => update(e.target.value)} />
        </label>
        <div className="polygon-tools">
          <button type="button" disabled={!history.length} onClick={undo}>Undo edit</button>
          <button type="button" disabled={!text} onClick={() => { update(''); setView(tile) }}>Clear</button>
        </div>
        <div id={feedback} className={error ? 'region-error' : 'polygon-result'} role="status">
          {error || (result?.cells ? <><strong>{result.cells.toLocaleString('en-US')} {result.cells === 1 ? 'cell' : 'cells'} selected</strong>
            <br />{(result.cells * grid.metres ** 2 / 10000).toFixed(2)} ha · {grid.metres} m grid</> : 'Add at least 3 vertices.')}
        </div>
      </div>
    </div>
    <div className="polygon-actions">
      <button type="button" onClick={() => close()}>Cancel</button>
      <button type="button" className="primary" disabled={!!error || !result?.cells} onClick={() => close(area)}>Apply polygon</button>
    </div>
  </dialog>
}
