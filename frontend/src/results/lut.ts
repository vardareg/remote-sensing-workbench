import type { GridValues } from '../api/results'

export type Palette = 'lut' | 'gray'
export type ScaleMode = 'fixed' | 'auto'
type Rgb = readonly [number, number, number]
type Stop = readonly [number, Rgb]

// Colorblind-safe perceptually ordered diverging ramps (no rainbow scales).
const NDVI_STOPS: readonly Stop[] = [
  [0.00, [94, 79, 64]],     // -1: mineral brown-slate (water / bare)
  [0.25, [156, 138, 114]],  // -0.5: muted stone
  [0.50, [227, 229, 222]],  //  0: neutral pale mineral
  [0.72, [132, 180, 146]],  // +0.44: coastal sage
  [1.00, [20, 99, 72]],     // +1: deep pine-emerald vegetation
]

const NDWI_STOPS: readonly Stop[] = [
  [0.00, [150, 114, 72]],   // -1: dry ochre-stone
  [0.30, [204, 186, 158]],  // -0.4: pale dry earth
  [0.50, [229, 234, 233]],  //  0: neutral pale mineral
  [0.75, [92, 162, 174]],   // +0.5: coastal cyan-slate
  [1.00, [14, 79, 107]],    // +1: deep Aegean water
]

const NDMI_STOPS: readonly Stop[] = [
  [0, [126, 65, 15]], [0.25, [218, 159, 85]], [0.5, [241, 238, 226]],
  [0.75, [108, 188, 177]], [1, [0, 88, 89]],
]

const NBR_STOPS: readonly Stop[] = [
  [0, [137, 53, 30]], [0.25, [221, 137, 97]], [0.5, [241, 235, 226]],
  [0.75, [159, 156, 207]], [1, [65, 50, 133]],
]

const CHANGE_STOPS: readonly Stop[] = [
  [0, [123, 49, 9]], [0.42, [207, 112, 34]], [0.5, [245, 244, 235]],
  [0.58, [65, 143, 187]], [1, [19, 59, 119]],
]

const GRAY_STOPS: readonly Stop[] = [
  [0.00, [18, 23, 25]],
  [1.00, [242, 244, 243]],
]

export function stopsFor(band: string, palette: Palette): readonly Stop[] {
  if (palette === 'gray') return GRAY_STOPS
  if (['deltaNDVI', 'deltaNDWI', 'deltaNDMI', 'dNBR'].includes(band.replace(/^Δ/, 'delta'))) return CHANGE_STOPS
  if (band.toUpperCase() === 'NDMI') return NDMI_STOPS
  if (band.toUpperCase() === 'NBR') return NBR_STOPS
  if (band.toUpperCase() === 'NDWI') return NDWI_STOPS
  return band.toUpperCase() === 'NDVI' ? NDVI_STOPS : GRAY_STOPS
}

export function sampleRgb(stops: readonly Stop[], t: number): Rgb {
  const clamped = Math.max(0, Math.min(1, t))
  for (let i = 1; i < stops.length; i++) {
    const [t1, c1] = stops[i]
    if (clamped <= t1) {
      const [t0, c0] = stops[i - 1]
      const f = t1 === t0 ? 0 : (clamped - t0) / (t1 - t0)
      return [
        Math.round(c0[0] + (c1[0] - c0[0]) * f),
        Math.round(c0[1] + (c1[1] - c0[1]) * f),
        Math.round(c0[2] + (c1[2] - c0[2]) * f),
      ]
    }
  }
  return stops[stops.length - 1][1]
}

export type LutScale = { min: number, max: number, tMin: number, tMax: number, zeroPct: number | null }

export function lutGradientCss(band: string, palette: Palette, tMin = 0, tMax = 1) {
  const stops = stopsFor(band, palette)
  // A one-sided scale still uses the palette's exact interior breakpoints.
  const inside = stops.filter(([t]) => t > tMin && t < tMax).map(([t]) => (t - tMin) / (tMax - tMin))
  const samples = [0, ...inside, 1].map(f => {
    const [r, g, b] = sampleRgb(stops, tMin + (tMax - tMin) * f)
    return `rgb(${r}, ${g}, ${b}) ${Number((f * 100).toFixed(6))}%`
  })
  return `linear-gradient(to right, ${samples.join(', ')})`
}

export function computeRange(values: readonly (number | null)[], scaleMode: ScaleMode): { min: number, max: number } | null {
  if (scaleMode === 'fixed') return { min: -1, max: 1 }
  let min = Infinity
  let max = -Infinity
  for (const v of values) {
    if (v === null || !Number.isFinite(v)) continue
    if (v < min) min = v
    if (v > max) max = v
  }
  return Number.isFinite(min) ? { min, max } : null
}

export function datedScale(role: 'before' | 'after' | 'difference'): LutScale {
  const range = role === 'difference' ? 2 : 1
  return { min: -range, max: range, tMin: 0, tMax: 1, zeroPct: 50 }
}

/**
 * Anchors 0 at the diverging neutral midpoint (t = 0.5) for spectral indices even in auto mode:
 * - mixed signs: symmetric [-absMax, +absMax] so 0 stays at 50%
 * - all >= 0: uses positive half [0.5, 1.0] mapped over [0, max]
 * - all <= 0: uses negative half [0.0, 0.5] mapped over [min, 0]
 */
export function resolveLutScale(
  values: readonly (number | null)[],
  scaleMode: ScaleMode,
  palette: Palette,
): LutScale | null {
  const range = computeRange(values, scaleMode)
  if (!range) return null
  if (scaleMode === 'fixed') return { min: -1, max: 1, tMin: 0, tMax: 1, zeroPct: 50 }
  if (palette === 'gray') {
    const span = range.max - range.min
    if (!span) return { ...range, tMin: .5, tMax: .5, zeroPct: range.min === 0 ? 50 : null }
    const zeroPct = range.min <= 0 && range.max >= 0 ? (0 - range.min) / span * 100 : null
    return { min: range.min, max: range.max, tMin: 0, tMax: 1, zeroPct }
  }
  if (range.min < 0 && range.max > 0) {
    const absMax = Math.max(Math.abs(range.min), Math.abs(range.max))
    return { min: -absMax, max: absMax, tMin: 0, tMax: 1, zeroPct: 50 }
  }
  if (range.min === 0 && range.max === 0) {
    return { min: 0, max: 0, tMin: 0.5, tMax: 0.5, zeroPct: 50 }
  }
  if (range.min >= 0) {
    return { min: 0, max: range.max, tMin: 0.5, tMax: 1, zeroPct: 0 }
  }
  return { min: range.min, max: 0, tMin: 0, tMax: 0.5, zeroPct: 100 }
}

export function scaleDescription(band: string, palette: Palette, mode: ScaleMode,
  scale: LutScale | null, role?: 'before' | 'after' | 'difference') {
  if (!scale) return 'No valid display values are available for automatic scaling.'
  const { min, max, zeroPct } = scale
  const display = (n: number) => Number(n.toPrecision(5))
  const ramp = palette === 'gray' ? 'Grayscale' : band + ' colors'
  if (min === max) return `All valid display values are ${display(min)}. The map uses one color.`
  const range = `${display(min)} to ${display(max)}`
  if (role === 'difference') return `${ramp} · ${range}. Zero change is centered. Values outside this range keep their original numbers.`
  if (role) return `${ramp} · ${range}. Both dates use this scale for the same index and palette. Zero is centered.`
  if (mode === 'fixed') return `${ramp} · ${range}. Compare colors across runs using the same index and palette.`
  const zero = zeroPct == null ? 'Zero is outside this range.'
    : zeroPct === 0 ? 'Zero is at the left edge.'
    : zeroPct === 100 ? 'Zero is at the right edge.'
    : zeroPct === 50 ? 'Zero is centered.' : `Zero is at ${display(zeroPct)}% of the scale.`
  return `${ramp} · ${range}. ${zero}`
}

function normalizedT(value: number, scale: { min: number, max: number, tMin?: number, tMax?: number }) {
  const tMin = scale.tMin ?? 0
  const tMax = scale.tMax ?? 1
  const f = scale.max === scale.min ? 0.5 : (value - scale.min) / (scale.max - scale.min)
  return tMin + (tMax - tMin) * Math.max(0, Math.min(1, f))
}

export function colorForValue(
  value: number | null,
  band: string,
  palette: Palette,
  range: { min: number, max: number, tMin?: number, tMax?: number } | null,
): string | null {
  if (value === null || !range) return null
  const [r, g, b] = sampleRgb(stopsFor(band, palette), normalizedT(value, range))
  return `rgb(${r}, ${g}, ${b})`
}

export function renderGridDataUrl(grid: GridValues, palette: Palette, scaleMode: ScaleMode, overviewScale?: LutScale | null): string | undefined {
  if (typeof document === 'undefined') return undefined
  const canvas = document.createElement('canvas')
  canvas.width = grid.width
  canvas.height = grid.height
  const ctx = canvas.getContext('2d')
  if (!ctx) return undefined
  const scale = overviewScale ?? resolveLutScale(grid.values, scaleMode, palette)
  const stops = stopsFor(grid.band, palette)
  const image = ctx.createImageData(grid.width, grid.height)
  const data = image.data
  for (let i = 0; i < grid.values.length; i++) {
    const v = grid.values[i]
    const offset = i * 4
    if (v === null || !scale) {
      data[offset + 3] = 0
      continue
    }
    const [r, g, b] = sampleRgb(stops, normalizedT(v, scale))
    data[offset] = r
    data[offset + 1] = g
    data[offset + 2] = b
    data[offset + 3] = 255
  }
  ctx.putImageData(image, 0, 0)
  return canvas.toDataURL('image/png')
}
