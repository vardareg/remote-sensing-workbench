import type { BandPreviewSpec, StretchMode } from '../api/library'

export type BandDisplayState = {
  mode: 'single' | 'composite'
  band: string
  r: string
  g: string
  b: string
  stretch: StretchMode
}

const STORAGE_KEY = 'iyte.bandDisplay.v1'
const MAX_ENTRIES = 60

function findBand(bands: readonly string[], target: string) {
  return bands.find(name => name.toLowerCase() === target.toLowerCase())
}

export function cirPreset(bands: readonly string[]) {
  const nir = findBand(bands, 'NIR')
  const red = findBand(bands, 'red')
  const green = findBand(bands, 'green')
  return nir && red && green ? { r: nir, g: red, b: green } : undefined
}

export function trueColorPreset(bands: readonly string[]) {
  const red = findBand(bands, 'red')
  const green = findBand(bands, 'green')
  const blue = findBand(bands, 'blue')
  return red && green && blue ? { r: red, g: green, b: blue } : undefined
}

export function defaultBandDisplay(bands: readonly string[]): BandDisplayState {
  const first = bands[0] ?? ''
  const trueColor = trueColorPreset(bands)
  if (trueColor) return { mode: 'composite', band: first, ...trueColor, stretch: 'band' }
  const cir = cirPreset(bands)
  if (cir) return { mode: 'composite', band: first, ...cir, stretch: 'band' }
  return {
    mode: 'single',
    band: first,
    r: bands[0] ?? '',
    g: bands[1] ?? bands[0] ?? '',
    b: bands[2] ?? bands[0] ?? '',
    stretch: 'band',
  }
}

export function normalizeBandDisplay(state: BandDisplayState | undefined, bands: readonly string[]): BandDisplayState {
  const fallback = defaultBandDisplay(bands)
  if (!state || !bands.length) return fallback
  const pick = (name: string, alternative: string) => bands.includes(name) ? name : alternative
  return {
    mode: bands.length < 2 ? 'single' : state.mode === 'single' ? 'single' : 'composite',
    band: pick(state.band, fallback.band),
    r: pick(state.r, fallback.r),
    g: pick(state.g, fallback.g),
    b: pick(state.b, fallback.b),
    stretch: state.stretch === 'shared' ? 'shared' : 'band',
  }
}

export function previewSpec(state: BandDisplayState, bands: readonly string[]): BandPreviewSpec | undefined {
  if (!bands.length) return undefined
  const normalized = normalizeBandDisplay(state, bands)
  if (normalized.mode === 'single') {
    return { mode: 'single', band: normalized.band, stretch: normalized.stretch }
  }
  return { mode: 'composite', r: normalized.r, g: normalized.g, b: normalized.b, stretch: normalized.stretch }
}

export function matchesPreset(state: BandDisplayState, preset?: { r: string, g: string, b: string }) {
  return !!preset && state.mode === 'composite'
    && state.r === preset.r && state.g === preset.g && state.b === preset.b
}

export function displayCaption(state: BandDisplayState, bands: readonly string[]) {
  const normalized = normalizeBandDisplay(state, bands)
  const scaleSuffix = normalized.stretch === 'shared' ? ', shared scale' : ''
  if (normalized.mode === 'single') {
    const band = bands.includes(normalized.band) ? normalized.band : bands[0] ?? 'First band'
    return `Band: ${band} (single-band stretch${scaleSuffix})`
  }
  const spec = previewSpec(normalized, bands)
  if (!spec || spec.mode !== 'composite') return `Single-band stretch${scaleSuffix ? ' (shared scale)' : ''}`
  if (matchesPreset(normalized, trueColorPreset(bands))) {
    return `True color (R: ${spec.r}, G: ${spec.g}, B: ${spec.b}${scaleSuffix})`
  }
  if (matchesPreset(normalized, cirPreset(bands))) {
    return `False color CIR (R: ${spec.r}, G: ${spec.g}, B: ${spec.b}${scaleSuffix})`
  }
  return `Composite (R: ${spec.r}, G: ${spec.g}, B: ${spec.b}${scaleSuffix})`
}

export function compositeLegend(state: BandDisplayState) {
  return state.stretch === 'shared'
    ? 'Shared min to max scale'
    : 'Per-channel min to max'
}

function isStoredState(value: unknown): value is BandDisplayState {
  if (!value || typeof value !== 'object') return false
  const candidate = value as Record<string, unknown>
  return (candidate.mode === 'single' || candidate.mode === 'composite')
    && typeof candidate.band === 'string'
    && typeof candidate.r === 'string'
    && typeof candidate.g === 'string'
    && typeof candidate.b === 'string'
    && (candidate.stretch === 'band' || candidate.stretch === 'shared')
}

const memoryStore = new Map<string, BandDisplayState>()
const listeners = new Set<() => void>()
let storeVersion = 0
let memoryOnly = false

export function subscribeBandDisplay(listener: () => void) {
  listeners.add(listener)
  return () => { listeners.delete(listener) }
}

export function getBandDisplayVersion() {
  return storeVersion
}

function readStore(): Record<string, BandDisplayState> {
  if (typeof window === 'undefined' || memoryOnly) {
    return Object.fromEntries(memoryStore)
  }
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY)
    if (!raw) return {}
    const parsed = JSON.parse(raw) as unknown
    if (!parsed || typeof parsed !== 'object') return {}
    const result: Record<string, BandDisplayState> = {}
    for (const [key, value] of Object.entries(parsed)) {
      if (isStoredState(value)) result[key] = value
    }
    return result
  } catch {
    return Object.fromEntries(memoryStore)
  }
}

function writeStore(entries: Record<string, BandDisplayState>) {
  const keys = Object.keys(entries)
  const trimmed = keys.length > MAX_ENTRIES
    ? Object.fromEntries(keys.slice(-MAX_ENTRIES).map(key => [key, entries[key]]))
    : entries
  memoryStore.clear()
  for (const [key, value] of Object.entries(trimmed)) {
    memoryStore.set(key, value)
  }
  if (typeof window !== 'undefined' && !memoryOnly) {
    try {
      window.localStorage.setItem(STORAGE_KEY, JSON.stringify(trimmed))
    } catch {
      // A readable but stale localStorage must not override this session's changes.
      memoryOnly = true
    }
  }
  storeVersion++
  for (const listener of listeners) listener()
}

export function bandDisplayKeys(ids: { projectId?: string, itemId?: string, uploadId?: string }) {
  const keys: string[] = []
  if (ids.projectId) keys.push(`project:${ids.projectId}`)
  if (ids.itemId) keys.push(`item:${ids.itemId}`)
  if (ids.uploadId) keys.push(`upload:${ids.uploadId}`)
  return keys
}

export function readBandDisplay(keys: readonly string[], bands: readonly string[]): BandDisplayState {
  const store = readStore()
  for (const key of keys) {
    const saved = store[key]
    if (saved) return normalizeBandDisplay(saved, bands)
  }
  return defaultBandDisplay(bands)
}

export function hasSavedBandDisplay(key: string) {
  return !!readStore()[key]
}

export function saveBandDisplay(keys: readonly string[], state: BandDisplayState) {
  const clean = keys.filter(Boolean)
  if (!clean.length) return
  const store = readStore()
  for (const key of clean) {
    delete store[key]
    store[key] = state
  }
  writeStore(store)
}

export function clearBandDisplayMemoryForTests() {
  memoryOnly = false
  memoryStore.clear()
}
