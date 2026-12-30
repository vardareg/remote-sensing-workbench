import { useEffect, useMemo, useState } from 'react'
import { rasterValues, windowQuery, type GridValues, type Raster } from '../api/results'
import { renderGridDataUrl, type LutScale, type Palette, type ScaleMode } from './lut'
import { layerBox, visibleWindow, type View } from './selection'

export type DisplayLayer = {
  grid?: Raster
  id?: string
  palette: Palette
  scaleMode: ScaleMode
  scale?: LutScale | null
}

// The overview stays in place until a matching detail image has decoded.
// Cancel superseded requests and never stretch a previous selection over the next extent.
export function ZoomWindow({ grid, frame = grid, view, url, layer, opacity, pattern }: {
  grid: Raster, frame?: Raster, view: View, url: string, layer: DisplayLayer, opacity: number, pattern: string
}) {
  const { column, row, width, height } = visibleWindow(grid, view, frame)
  const { id, palette, scaleMode, scale } = layer
  const preview = id ? '' : url
  const [detail, setDetail] = useState<{ src?: string, grid?: GridValues, error?: boolean }>({})
  const src = useMemo(() => detail.grid
    ? renderGridDataUrl(detail.grid, palette, scaleMode, scale)
    : detail.src, [detail, palette, scaleMode, scale])
  useEffect(() => {
    if (width <= 0 || height <= 0) return
    const controller = new AbortController()
    const { signal } = controller
    const area = { column, row, width, height }
    let objectUrl: string | undefined
    const timer = setTimeout(async () => {
      try {
        if (id) {
          const values = await rasterValues(id, signal, grid, area)
          if (!signal.aborted) setDetail({ grid: values })
          return
        }
        // Fetch the PNG once. A separate SVG request would repeat the full integrity scan.
        const response = await fetch(preview + (preview.includes('?') ? '&' : '?') + windowQuery(area), { signal })
        if (!response.ok || response.headers.get('Content-Type') !== 'image/png') throw new Error('Missing preview')
        const blob = await response.blob()
        if (signal.aborted) return
        objectUrl = URL.createObjectURL(blob)
        const image = new Image()
        image.src = objectUrl
        await image.decode()
        if (!signal.aborted) setDetail({ src: objectUrl })
      } catch {
        if (!signal.aborted) setDetail({ error: true })
      }
    }, 180)
    return () => {
      clearTimeout(timer)
      controller.abort()
      if (objectUrl) URL.revokeObjectURL(objectUrl)
    }
  }, [grid, column, row, width, height, preview, id])
  const { x, y, w, h } = layerBox(grid, frame)
  if (width <= 0 || height <= 0) return null
  const box = { x: x + w * column / grid.width, y: y + h * row / grid.height,
    width: w * width / grid.width, height: h * height / grid.height }
  if (!src) {
    return <text x={box.x + 6 / view.zoom} y={box.y + 14 / view.zoom} fontSize={10 / view.zoom}
      fill="white" stroke="#18252f" strokeWidth={2 / view.zoom} paintOrder="stroke" pointerEvents="none">
      {detail.error ? 'Detail unavailable · showing overview' : 'Loading detail…'}
    </text>
  }
  return <g pointerEvents="none">
    <rect {...box} fill={pattern} />
    <image {...box} href={src} preserveAspectRatio="none" opacity={opacity / 100}
      className="raster-detail" style={{ imageRendering: 'pixelated' }} />
  </g>
}
