import { expect, test } from 'vitest'
import type { Metadata } from '../api/results'
import { bundleShortcut } from './selection'

function index(artifactId: string, ...bandNames: string[]): Metadata {
  return {
    artifactId, type: 'DERIVED_RASTER', previewUrl: '/preview', profileUrl: null, bundleUrl: null,
    raster: { bandNames, srid: 4326, west: 26.6, north: 38.35, east: 26.64, south: 38.29, width: 4, height: 3 },
  }
}

test('historical shortcuts use the exact published layer even for repeated or swapped indices', () => {
  const water = index('water', 'NDWI')
  const layers = [{ item: index('other', 'NDWI') }, { item: water }, { item: index('vegetation', 'NDVI') }]
  expect(bundleShortcut('ndwi', water, layers)).toEqual({ port: 'ndwi', label: 'NDWI', id: 'water' })
  expect(bundleShortcut('ndvi', water, layers)).toEqual({
    port: 'ndvi', label: 'NDWI', id: 'water', warning: 'Saved input ndvi contains NDWI.',
  })
})

test('a missing or inconsistent identity disables only the affected shortcut', () => {
  const water = index('water', 'NDWI')
  const layers = [{ item: water }]
  const shifted = index('water', 'NDWI')
  shifted.raster!.west -= 1
  for (const child of [index('water'), index('water', ''), index('water', 'NDVI'),
    index('missing', 'NDWI'), index('water', 'NDWI', 'NDVI'), shifted]) {
    expect(bundleShortcut('ndvi', child, layers).id).toBeUndefined()
  }
  expect(bundleShortcut('ndwi', water, layers).id).toBe('water')
})
