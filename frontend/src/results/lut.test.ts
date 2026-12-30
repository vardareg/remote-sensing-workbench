import { describe, expect, it } from 'vitest'
import { colorForValue, computeRange, datedScale, lutGradientCss, resolveLutScale, scaleDescription, stopsFor } from './lut'

describe('lut', () => {
  it('uses fixed -1..+1 range regardless of local values', () => {
    expect(computeRange([-0.5, -0.49], 'fixed')).toEqual({ min: -1, max: 1 })
    expect(computeRange([null, null], 'fixed')).toEqual({ min: -1, max: 1 })
    expect(resolveLutScale([-0.5, -0.49], 'fixed', 'lut')).toEqual({
      min: -1, max: 1, tMin: 0, tMax: 1, zeroPct: 50,
    })
  })

  it('computes real min..max in auto mode while ignoring nulls', () => {
    expect(computeRange([null, -0.5, 0.25, null], 'auto')).toEqual({ min: -0.5, max: 0.25 })
    expect(computeRange([null, null], 'auto')).toBeNull()
  })

  it('anchors 0 on the neutral midpoint in auto LUT mode', () => {
    expect(resolveLutScale([-0.5, 0.25], 'auto', 'lut')).toEqual({
      min: -0.5, max: 0.5, tMin: 0, tMax: 1, zeroPct: 50,
    })
    expect(resolveLutScale([0.1, 0.8], 'auto', 'lut')).toEqual({
      min: 0, max: 0.8, tMin: 0.5, tMax: 1, zeroPct: 0,
    })
    expect(resolveLutScale([-0.7, -0.1], 'auto', 'lut')).toEqual({
      min: -0.7, max: 0, tMin: 0, tMax: 0.5, zeroPct: 100,
    })
    expect(resolveLutScale([-0.5, 0.25], 'auto', 'gray')?.zeroPct).toBeCloseTo(66.666, 2)
  })

  it.each(['NDVI', 'NDWI'])('uses only the neutral color for zero-only %s grids', band => {
    const scale = resolveLutScale([0, null, 0], 'auto', 'lut')
    expect(scale).toEqual({ min: 0, max: 0, tMin: 0.5, tMax: 0.5, zeroPct: 50 })
    expect(colorForValue(0, band, 'lut', scale)).toBe(colorForValue(0, band, 'lut', { min: -1, max: 1 }))
  })

  it('maps null values to null color and differentiates NDVI vs NDWI ramps', () => {
    const range = { min: -1, max: 1 }
    expect(colorForValue(null, 'NDVI', 'lut', range)).toBeNull()
    expect(colorForValue(0.8, 'NDVI', 'lut', range)).not.toBe(colorForValue(0.8, 'NDWI', 'lut', range))
    expect(stopsFor('NDWI', 'gray')).toEqual(stopsFor('NDVI', 'gray'))
    expect(lutGradientCss('NDVI', 'lut')).toContain('linear-gradient')
    expect(lutGradientCss('NDVI', 'lut', 0.5, 1)).toContain('linear-gradient')
  })
})

it('keeps date scales identical and changes symmetric even for a one-sided sample', () => {
  expect(datedScale('before')).toEqual(datedScale('after'))
  expect(datedScale('before')).toMatchObject({ min: -1, max: 1 })
  const scale = datedScale('difference')
  expect(scale).toMatchObject({ min: -2, max: 2, zeroPct: 50 })
  for (const band of ['deltaNDVI', 'deltaNDWI', 'deltaNDMI', 'dNBR']) {
    expect(colorForValue(null, band, 'lut', scale)).toBeNull()
    expect(colorForValue(0, band, 'lut', scale)).toBe('rgb(245, 244, 235)')
    expect(colorForValue(-.2, band, 'lut', scale)).not.toEqual(colorForValue(.2, band, 'lut', scale))
  }
})

it('keeps zero at the measured position in grayscale, including endpoint and constant samples', () => {
  expect(resolveLutScale([-.2, .8], 'auto', 'gray')?.zeroPct).toBe(20)
  expect(resolveLutScale([0, .8], 'auto', 'gray')?.zeroPct).toBe(0)
  expect(resolveLutScale([-.2, 0], 'auto', 'gray')?.zeroPct).toBe(100)
  expect(resolveLutScale([0, 0], 'auto', 'gray')).toMatchObject({ zeroPct: 50, tMin: .5, tMax: .5 })
  expect(resolveLutScale([.1, .8], 'auto', 'gray')?.zeroPct).toBeNull()
})

it.each(['lut', 'gray'] as const)('describes the applied %s scale on one or two dates', palette => {
  const fixed = resolveLutScale([.5], 'fixed', palette)
  const description = scaleDescription('NDVI', palette, 'fixed', fixed)
  expect(description).toContain(palette === 'lut' ? 'NDVI colors' : 'Grayscale')
  expect(description).toContain('same index and palette')
  const automatic = (values: (number | null)[]) =>
    scaleDescription('NDVI', palette, 'auto', resolveLutScale(values, 'auto', palette))
  expect(automatic([-.2, .8])).toContain(palette === 'lut' ? '-0.8 to 0.8. Zero is centered' : '-0.2 to 0.8. Zero is at 20%')
  expect(automatic([.2, .8])).toContain(palette === 'lut' ? 'left edge' : 'outside')
  expect(automatic([-.8, -.2])).toContain(palette === 'lut' ? 'right edge' : 'outside')
  expect(automatic([null, 0])).toContain('one color')
  expect(automatic([null, null])).toContain('No valid display values')
  for (const role of ['before', 'after'] as const) {
    expect(scaleDescription('NDWI', palette, 'fixed', datedScale(role), role)).toContain('-1 to 1. Both dates')
  }
  expect(scaleDescription('dNBR', palette, 'fixed', datedScale('difference'), 'difference'))
    .toContain('-2 to 2. Zero change is centered')
})

it('keeps the exact color breakpoints when showing only half of the scientific scale', () => {
  const scale = resolveLutScale([0, 1], 'auto', 'lut')!
  const bar = lutGradientCss('NDVI', 'lut', scale.tMin, scale.tMax)
  for (const position of [0, .44, 1]) {
    expect(bar).toContain(colorForValue(position, 'NDVI', 'lut', scale) + ' ' + Math.round(100 * position) + '%')
  }
})
