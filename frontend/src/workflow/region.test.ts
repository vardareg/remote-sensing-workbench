import { expect, it } from 'vitest'
import { compatible } from '../jobs/RunForm'
import { pointAt, initialView, moveView, visibleWindow } from '../results/selection'
import { validGrid } from '../api/results'
import { fullSceneGB, fullTile, isRegion, selection, square } from './region'

const tile = { width: 10980, height: 10980, transform: [399960, 10, 0, 4300020, 0, -10],
  epsg: 32635, noData: 0, bands: [], metres: 10 }
const urla = { epsg: 32635, west: 467320, north: 4242420, south: 4240420, east: 469320 }

it('includes both dates and the four difference layers in full-overlap storage estimates', () => {
  const sentinel = { version: 1 as const, grids: [tile] }
  const landsat = { version: 2 as const, grids: [{ ...tile, width: 7751, height: 7871, metres: 30 }] }
  expect(fullSceneGB(sentinel, false)).toBe('7.2')
  expect(fullSceneGB(sentinel, true)).toBe('16.9')
  expect(fullSceneGB(landsat, false)).toBe('5.2')
  expect(fullSceneGB(landsat, true)).toBe('12.4')
})

it('resolves closed centre boundaries without deriving pixels from a geographic envelope', () => {
  expect(square(tile, 6836, 5860)).toEqual(urla)
  expect(selection(tile, urla)).toMatchObject({ column: 6736, row: 5760, width: 200, height: 200 })
  expect(selection(tile, { ...urla, west: 467325 }).width).toBe(200)
  expect(selection(tile, { ...urla, west: 467326 }).width).toBe(199)
  expect(selection(tile, { ...urla, epsg: 32735 }).error).toBeTruthy()
  expect(selection(tile, { ...urla, east: 510000 }).error).toBeTruthy()
  expect(selection(tile, { ...urla, east: 467321 }).error).toBeTruthy()
})

it('distinguishes editable draft fields from executable whole-metre bounds', () => {
  for (const east of ['' as const, 469320.9]) {
    const editing = { ...urla, east }
    expect(isRegion(editing)).toBe(true)
    expect(selection(tile, editing).error).toMatch(/whole metres/)
  }
})

it('keeps projected map picks in cell space until the server transforms their centres', () => {
  const grid = { ...urla, srid: urla.epsg, width: 200, height: 200 }
  expect(validGrid(grid)).toBe(true)
  expect(validGrid({ ...grid, srid: 4326 })).toBe(false)
  expect(validGrid({ ...grid, srid: 32661 })).toBe(false)
  expect(validGrid({ ...grid, width: 201 })).toBe(false)
  expect(pointAt(grid, initialView, { x: 159.4, y: 119.4 })).toEqual({ column: 99, row: 99 })
  expect(pointAt(grid, { zoom: 2, dx: 0, dy: 0 }, { x: 158.8, y: 118.8 })).toEqual({ column: 99, row: 99 })
  expect(pointAt(grid, initialView, { x: 280, y: 120 })).toBeUndefined()
})

it('filters by server declarations and never guesses a product engine from its name', () => {
  const fixture = { id: 'x', displayName: 'X', ready: true, reason: null, version: '1',
    defaultProvider: true, capability: 'raster.prepare', supportedUploads: ['UPLOADED_GEOTIFF'] }
  const both = { ...fixture, id: 'y', defaultProvider: false, supportedUploads: [...fixture.supportedUploads, 'UPLOADED_PRODUCT'] }
  expect(compatible([fixture, both], ['UPLOADED_PRODUCT'])).toEqual([both])
  expect(compatible([fixture, both], ['UPLOADED_GEOTIFF'])).toEqual([fixture, both])
})

it('requires explicit tile bounds and keeps a region as the default', () => {
  expect(square(tile).fullScene).toBeUndefined()
  const full = fullTile(tile)
  expect(selection(tile, full)).toMatchObject({ column: 0, row: 0, width: 10980, height: 10980, error: undefined })
  expect(selection(tile, { ...full, fullScene: false }).error).toBeTruthy()
  expect(selection(tile, { ...full, east: 509759 }).error).toBeTruthy()
  expect(selection(tile, { ...urla, west: 465320, south: 4238420, east: 471320, north: 4244420 }))
    .toMatchObject({ column: 6536, row: 5560, width: 600, height: 600, error: undefined })
})

it.each([511, 512, 513, 600, 10980])('maps the last native cell through a clipped view at size %i', size => {
  const raster = { srid: tile.epsg, west: 399960, north: 4300020, width: size, height: size,
    east: 399960 + size * 10, south: 4300020 - size * 10 }
  const zoom = 64
  const view = moveView(raster, zoom, -1e6, -1e6)
  const area = visibleWindow(raster, view)
  expect(area.column + area.width).toBe(size)
  expect(area.row + area.height).toBe(size)
  expect(area.width).toBeLessThanOrEqual(512)
  const half = 120 * zoom / size
  expect(pointAt(raster, view, { x: 280 - half, y: 240 - half })).toEqual({ column: size - 1, row: size - 1 })
})

it('uses native 30 m cell centres for both shifted Landsat origins and the non-square full scene', () => {
  for (const shift of [0, 50]) {
    const scene = { ...tile, width: 7751, height: 7871, metres: 30,
      transform: [353985 - shift * 30, 30, 0, 4423815, 0, -30] }
    const area = { epsg: 32635, west: 465320, south: 4238420, east: 471320, north: 4244420 }
    expect(selection(scene, area)).toMatchObject({ column: 3711 + shift, row: 5980, width: 200, height: 200 })
    expect(selection(scene, { ...area, west: 465330 }).width).toBe(200)
    expect(selection(scene, { ...area, west: 465331 }).width).toBe(199)
    expect(selection(scene, square(scene))).toMatchObject({ width: 200, height: 200, error: undefined })
    expect(selection(scene, fullTile(scene))).toMatchObject({ width: 7751, height: 7871, error: undefined })
    const grid = { ...fullTile(scene), srid: 32635, width: 7751, height: 7871 }
    expect(validGrid(grid)).toBe(true)
    expect(validGrid({ ...grid, east: grid.east - 10 })).toBe(false)
  }
})

it('keeps an L-shaped ROI in one scalar and counts only selected centres', () => {
  const area = { ...urla, east: 467720, north: 4240720,
    polygon: '467320 4240420,467720 4240420,467720 4240520,467520 4240520,467520 4240720,467320 4240720' }
  expect(isRegion(area)).toBe(true)
  expect(selection(tile, area)).toMatchObject({ cells: 800, width: 40, height: 30, error: undefined })
  expect(selection(tile, { ...area, west: 467310 }).error).toMatch(/bounds/)
  expect(selection(tile, { ...area, fullScene: true }).error).toMatch(/Full scene/)
  expect(selection(tile, { ...area, polygon: '467320 4240420,467720 4240720,467720 4240420,467320 4240720' }).error).toMatch(/intersect/)
  expect(selection(tile, { ...area, polygon: '1 1,2 2,3 3' }).error).toMatch(/zero area/)
  expect(selection(tile, { ...area, polygon: '1 1,2 2,1 1' }).error).toMatch(/distinct/)
})

it('counts sloping boundary centres and detects sub-pixel and disjoint shapes', () => {
  const grid = { ...tile, transform: [0, 10, 0, 1000, 0, -10], width: 100, height: 100 }
  const area = { epsg: grid.epsg, west: 0, south: 0, east: 30, north: 30, polygon: '0 0,30 0,0 30' }
  expect(selection(grid, area).cells).toBe(6)
  expect(selection(grid, { ...area, polygon: '0 30,30 0,0 0' }).cells).toBe(6)
  expect(selection(grid, { ...area, east: 6, north: 6, polygon: '0 0,6 0,0 6' }).error).toMatch(/centre/)
  expect(selection(tile, area).error).toMatch(/does not intersect/)
})
