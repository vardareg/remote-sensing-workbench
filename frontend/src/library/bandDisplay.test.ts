import { afterEach, describe, expect, it, vi } from 'vitest'
import { formatBytes, formatCoordInput } from '../format'
import {
  bandDisplayKeys,
  clearBandDisplayMemoryForTests,
  compositeLegend,
  defaultBandDisplay,
  displayCaption,
  hasSavedBandDisplay,
  subscribeBandDisplay,
  normalizeBandDisplay,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
} from './bandDisplay'

afterEach(() => {
  vi.unstubAllGlobals()
  clearBandDisplayMemoryForTests()
})

describe('bandDisplay', () => {
  it.each(['denied', 'quota'])('retains Guided preferences when storage fails (%s)', failure => {
    const storage = {
      getItem: () => null,
      setItem() { throw new Error('Quota exceeded') },
    }
    vi.stubGlobal('window', {
      get localStorage() {
        if (failure === 'denied') throw new Error('Storage denied')
        return storage
      },
    })
    const key = 'project:guided'
    const bands = ['green', 'red', 'NIR']
    const choice = { ...defaultBandDisplay(bands), r: 'red' }
    const seen: boolean[] = []
    const unsubscribe = subscribeBandDisplay(() => seen.push(hasSavedBandDisplay(key)))
    try {
      for (let render = 0; render < 2; render++) {
        if (!hasSavedBandDisplay(key)) saveBandDisplay([key], choice)
      }
      expect(seen).toEqual([true])
      expect(readBandDisplay([key], bands)).toEqual(choice)
    } finally {
      unsubscribe()
    }
  })

  it('defaults green/red/NIR imagery to honest CIR false-color composite', () => {
    const bands = ['green', 'red', 'NIR']
    const state = defaultBandDisplay(bands)
    expect(state).toEqual({ mode: 'composite', band: 'green', r: 'NIR', g: 'red', b: 'green', stretch: 'band' })
    expect(displayCaption(state, bands)).toBe('False color CIR (R: NIR, G: red, B: green)')
    expect(previewSpec(state, bands)).toEqual({ mode: 'composite', r: 'NIR', g: 'red', b: 'green', stretch: 'band' })
    expect(compositeLegend(state)).toBe('Per-channel min to max')
  })

  it('defaults red/green/blue imagery to true color composite', () => {
    const bands = ['blue', 'green', 'red']
    const state = defaultBandDisplay(bands)
    expect(state).toEqual({ mode: 'composite', band: 'blue', r: 'red', g: 'green', b: 'blue', stretch: 'band' })
    expect(displayCaption(state, bands)).toBe('True color (R: red, G: green, B: blue)')
  })

  it('builds single-band preview spec cleanly including shared stretch', () => {
    const bands = ['green', 'red', 'NIR']
    const state = { mode: 'single' as const, band: 'NIR', r: 'NIR', g: 'red', b: 'green', stretch: 'shared' as const }
    expect(previewSpec(state, bands)).toEqual({ mode: 'single', band: 'NIR', stretch: 'shared' })
    expect(displayCaption(state, bands)).toBe('Band: NIR (single-band stretch, shared scale)')
    expect(compositeLegend(state)).toBe('Shared min to max scale')
  })

  it('persists and prioritizes project, item and upload band selections consistently', () => {
    const bands = ['green', 'red', 'NIR']
    const itemChoice = { mode: 'composite' as const, band: 'green', r: 'red', g: 'green', b: 'NIR', stretch: 'shared' as const }
    const projectChoice = { mode: 'single' as const, band: 'red', r: 'NIR', g: 'red', b: 'green', stretch: 'band' as const }
    saveBandDisplay(bandDisplayKeys({ itemId: 'item-1', uploadId: 'upload-1' }), itemChoice)
    expect(readBandDisplay(bandDisplayKeys({ projectId: 'proj-1', itemId: 'item-1' }), bands)).toEqual(itemChoice)
    saveBandDisplay(bandDisplayKeys({ projectId: 'proj-1' }), projectChoice)
    expect(readBandDisplay(bandDisplayKeys({ projectId: 'proj-1', itemId: 'item-1' }), bands)).toEqual(projectChoice)
    expect(readBandDisplay(bandDisplayKeys({ itemId: 'item-1' }), bands)).toEqual(itemChoice)
  })

  it('normalizes stale band names to valid bands for the target raster', () => {
    const bands = ['green', 'red', 'NIR']
    const stale = { mode: 'composite' as const, band: 'blue', r: 'blue', g: 'red', b: 'swir', stretch: 'shared' as const }
    expect(normalizeBandDisplay(stale, bands)).toEqual({
      mode: 'composite', band: 'green', r: 'NIR', g: 'red', b: 'green', stretch: 'shared',
    })
  })

  it('formats byte units with non-breaking spaces and rounds clicked coordinates cleanly', () => {
    expect(formatBytes(19008)).toContain('\u00a0KB')
    expect(formatCoordInput(26.70399999973318)).toBe('26.704')
    expect(formatCoordInput(38.34600000026682)).toBe('38.346')
  })
})
