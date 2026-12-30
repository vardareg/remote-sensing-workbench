import { histogramBoundary, pointCsv } from './LayerPanel'
import { initialView, moveView, originalId, pointAt, sameGrid, supportsPixelGrid, svgPoint } from './selection'
import { renderToStaticMarkup } from 'react-dom/server'
import { afterEach, expect, it, vi } from 'vitest'
import type { Job, Output, Stage } from '../api/jobs'
import type { Definition } from '../api/pipelines'
import { expand, sample, type Metadata } from '../api/results'
import { geoTiffUrl } from '../api/runs'
import { formatPackageSize } from '../format'
import { bandDisplayKeys, clearBandDisplayMemoryForTests, saveBandDisplay } from '../library/bandDisplay'
import { inspectionSession } from './inspection'
import { ProfileView } from './ProfileView'
import { RasterMap } from './RasterMap'
import { Results } from './Results'
import { contains, mapPoint, preparedId, resultBundles, resultList } from './selection'

const bounds = { srid: 4326, width: 4, height: 3, west: 26.6, south: 38.29, east: 26.64, north: 38.35 }
it('limits the pixel grid to 64 pixels on each axis', () => {
  expect(supportsPixelGrid({ width: 64, height: 64 })).toBe(true)
  expect(supportsPixelGrid({ width: 65, height: 64 })).toBe(false)
  expect(supportsPixelGrid({ width: 64, height: 65 })).toBe(false)
  expect(supportsPixelGrid(null)).toBe(false)
})

const uuid = (n: number) => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`
const raster: Metadata = {
  type: 'DERIVED_RASTER', artifactId: uuid(1), raster: bounds, numericGeoTiff: true,
  previewUrl: `/api/artifacts/${uuid(1)}/preview`, profileUrl: null, bundleUrl: null,
}
const prepared = { type: 'PREPARED_RASTER', artifactId: uuid(2) }
const bundle = { type: 'RESULT_BUNDLE', artifactId: uuid(3), bundleUrl: `/api/artifacts/${uuid(3)}/bundle` }
const profile = { type: 'SPECTRAL_PROFILE', artifactId: uuid(4), profileUrl: `/api/artifacts/${uuid(4)}/profile` }
const stored = {
  preparedRasterId: prepared.artifactId, coordinate: { longitude: 26.625, latitude: 38.32 },
  pixel: { column: 2, row: 1 }, bands: [{ name: 'green', value: 0 }, { name: 'red', value: null }, { name: 'NIR', value: 3006 }],
}
const times = { startedAt: null, finishedAt: null, updatedAt: '', failure: null }
function stage(stageId: string, outputs: Record<string, Output>): Stage {
  return {
    ...times, stageId, outputs, planPosition: 0, pluginId: 'plugin', pluginVersion: '1',
    state: 'SUCCEEDED', progress: 100, skipReason: null, causalStageId: null,
  }
}
const job: Job = {
  ...times, jobId: uuid(5), pipelineId: 'pipeline', revision: 3, state: 'SUCCEEDED',
  progress: 100, provider: null, submittedAt: '', results: { analysis: bundle },
  stages: [
    stage('other', { preparedRaster: { ...prepared, artifactId: uuid(6) } }),
    stage('prepare', { preparedRaster: prepared }), stage('compute', { result: raster }),
  ],
}
const edge = {
  id: 'a', source: { stageId: 'prepare', portName: 'preparedRaster' },
  target: { stageId: 'compute', portName: 'raster' },
}
const definition: Definition = {
  id: 'pipeline', revision: 3, name: 'example', parameters: {}, stages: [], inputs: [], results: [], edges: [edge],
}
afterEach(() => vi.unstubAllGlobals())

it('requires eligible index metadata even for a successful stage', () => {
  expect(geoTiffUrl(uuid(7), job, { ...raster, numericGeoTiff: false })).toBeUndefined()
  expect(geoTiffUrl(uuid(7), job, { ...raster, numericGeoTiff: undefined })).toBeUndefined()
})

it('labels binary file size units consistently across the MiB boundary', () => {
  expect(formatPackageSize(582)).toMatch(/582\sB$/)
  expect(formatPackageSize(722048)).toMatch(/705[.,]1\sKiB$/)
  expect(formatPackageSize(1048576)).toMatch(/1[.,]00\sMiB$/)
})

it('targets the active stage output, including bundle children, repeated indices and older runs', () => {
  const project = uuid(7)
  const copy = { ...raster, artifactId: uuid(8) }
  const repeated = { ...job, stages: [...job.stages, stage('again', { result: copy })] }
  const url = (run: string, layer: string) => `/api/projects/${project}/runs/${run}/layers/${layer}/geotiff`
  expect(geoTiffUrl(project, repeated, raster)).toBe(url(job.jobId, raster.artifactId))
  expect(geoTiffUrl(project, repeated, copy)).toBe(url(job.jobId, copy.artifactId))
  expect(geoTiffUrl(project, job, copy)).toBeUndefined()
  expect(geoTiffUrl(project, job, raster)).toBe(url(job.jobId, raster.artifactId))
})

it('excludes diagnostic outputs, failed stages, unrelated IDs and non-index layers', () => {
  for (const state of ['FAILED', 'RUNNING', 'QUEUED'] as const) {
    expect(geoTiffUrl(uuid(7), { ...job, state }, raster)).toBeUndefined()
  }
  for (const item of [bundle, prepared, profile, { ...raster, type: 'SOURCE_RASTER' },
    { ...raster, type: 'THRESHOLD_REPORT' }, { ...raster, artifactId: uuid(22) }]) {
    expect(geoTiffUrl(uuid(7), job, item)).toBeUndefined()
  }
  const failed = { ...stage('broken', { result: raster }), state: 'FAILED' as const }
  expect(geoTiffUrl(uuid(7), { ...job, stages: [failed] }, raster)).toBeUndefined()
  expect(geoTiffUrl('../', job, raster)).toBeUndefined()
})

it('selects terminal results on success and only diagnostic outputs on failure', () => {
  expect(resultList(job)).toEqual([{ name: 'analysis', output: bundle }])
  expect(resultList({ ...job, state: 'RUNNING' })).toEqual([])
  const failed = { ...job, state: 'FAILED' as const }
  expect(resultList(failed).map(item => item.name)).toEqual([
    'other.preparedRaster', 'prepare.preparedRaster', 'compute.result',
  ])
  const html = renderToStaticMarkup(<Results project={uuid(7)} job={failed} />)
  expect(html).toContain('Diagnostic outputs')
  expect(html).not.toContain('analysis')
})

it('groups bundle aliases by artifact while preserving distinct bundles and excluding other results', () => {
  const other = { ...bundle, artifactId: uuid(8) }
  expect(resultBundles({ analysis: bundle, raster, other, archive: { ...bundle }, profile })).toEqual([
    { output: bundle, names: ['analysis', 'archive'] },
    { output: other, names: ['other'] },
  ])
  expect(resultBundles({ raster, profile })).toEqual([])
})

it('uses the actual upstream named output in this job and exact revision', () => {
  expect(preparedId(job, raster, definition)).toBe(prepared.artifactId)
  expect(preparedId(job, prepared)).toBe(prepared.artifactId)
  expect(preparedId(job, raster, { ...definition, revision: 2 })).toBeUndefined()
  expect(preparedId(job, { ...raster, artifactId: uuid(9) }, definition)).toBeUndefined()
  const second = { ...edge, id: 'b', source: { ...edge.source, stageId: 'other' } }
  expect(preparedId(job, raster, { ...definition, edges: [edge, second] })).toBeUndefined()
})

it('maps west to east and north to south with exclusive east and south edges', () => {
  const point = mapPoint(bounds, 2.5 / 4, 1.5 / 3)
  expect(point.longitude).toBeCloseTo(26.625, 12)
  expect(point.latitude).toBeCloseTo(38.32, 12)
  expect(contains(bounds, mapPoint(bounds, 0, 0))).toBe(true)
  expect(contains(bounds, mapPoint(bounds, 1, 0))).toBe(false)
  expect(contains(bounds, mapPoint(bounds, 0, 1))).toBe(false)
  expect(contains(bounds, mapPoint(bounds, -0.1, 0))).toBe(false)
})

it('shows preview bounds and keeps coordinate entry when an auxiliary preview is absent', () => {
  const html = renderToStaticMarkup(<RasterMap item={raster} label="NDVI" source={prepared.artifactId} />)
  for (const text of ['26.600°E', '26.640°E', '38.350°N', '38.290°N', raster.previewUrl!]) expect(html).toContain(text)
  const missing = renderToStaticMarkup(
    <RasterMap item={{ ...raster, previewUrl: null }} label="NDVI" source={prepared.artifactId} />,
  )
  expect(missing).toContain('Preview unavailable')
  expect(missing).toContain('Inspect coordinate')
})

it('uses the saved project band display on multiband results and offers band settings', () => {
  clearBandDisplayMemoryForTests()
  const multiband: Metadata = {
    type: 'PREPARED_RASTER', artifactId: uuid(11),
    raster: { ...bounds, bandNames: ['green', 'red', 'NIR'] },
    previewUrl: `/api/artifacts/${uuid(11)}/preview`, profileUrl: null, bundleUrl: null,
  }
  saveBandDisplay(bandDisplayKeys({ projectId: 'proj-bands' }), {
    mode: 'composite', band: 'green', r: 'red', g: 'green', b: 'NIR', stretch: 'shared',
  })
  const html = renderToStaticMarkup(
    <RasterMap project="proj-bands" item={multiband} label="Prepared image" source={multiband.artifactId} />,
  )
  expect(html).toContain('Composite (R: red, G: green, B: NIR, shared scale)')
  expect(html).toContain('?r=red&amp;g=green&amp;b=NIR&amp;stretch=shared')
  expect(html).toContain('Shared min to max scale')
  expect(html).toContain('Band display &amp; compare')
  clearBandDisplayMemoryForTests()

  const derivedWithSource = renderToStaticMarkup(
    <RasterMap project="proj-derived" item={raster} label="NDVI" source={prepared.artifactId}
      layers={[{ label: 'Original', url: `/api/artifacts/${uuid(12)}/preview`, bandNames: ['green', 'red', 'NIR'], isMultiband: true }]} />,
  )
  expect(derivedWithSource).toContain('Bands &amp; compare')
})

it('displays labelled bands in server order and distinguishes zero from NoData', () => {
  const html = renderToStaticMarkup(<ProfileView profile={stored} title="Pipeline profile" />)
  expect(html).toContain('Col 2, Row 1')
  expect(html).toMatch(/green.*<dd class="mono">0<\/dd>.*red.*NoData.*NIR.*3006/)
})

it('follows bundle metadata and validates each child link', async () => {
  const children = { ndvi: raster, ndwi: { ...raster, artifactId: uuid(7), previewUrl: null }, profile }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(bundle)).mockResolvedValueOnce(Response.json(children))
    .mockResolvedValueOnce(Response.json(bundle)).mockResolvedValueOnce(Response.json({
      ...children, profile: { ...profile, profileUrl: '/api/other' },
    }))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect(await expand(bundle, signal)).toEqual(children)
  expect(fetch.mock.calls.map(call => call[0])).toEqual([`/api/artifacts/${bundle.artifactId}`, bundle.bundleUrl])
  await expect(expand(bundle, signal)).rejects.toThrow('Unexpected response')
})

it('samples through M5 and follows the new profile URL without submitting a job', async () => {
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(profile, { status: 201 }))
    .mockResolvedValueOnce(Response.json(stored))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  expect(await sample(prepared.artifactId, stored.coordinate, signal)).toEqual(stored)
  expect(fetch.mock.calls.map(call => call[0])).toEqual(['/api/analysis/spectral-profile', profile.profileUrl])
  expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ preparedRasterId: prepared.artifactId, ...stored.coordinate })
})

it('surfaces an invalid coordinate and rejects a mismatched profile source', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json({ detail: 'INVALID_COORDINATE' }, { status: 422 }))
    .mockResolvedValueOnce(Response.json(profile)).mockResolvedValueOnce(Response.json({ ...stored, preparedRasterId: uuid(8) })))
  const { signal } = new AbortController()
  await expect(sample(prepared.artifactId, stored.coordinate, signal)).rejects.toThrow('INVALID_COORDINATE')
  await expect(sample(prepared.artifactId, stored.coordinate, signal)).rejects.toThrow('Unexpected profile source')
})

it('explains an empty results destination after a completed job', () => {
  const html = renderToStaticMarkup(<Results project={uuid(7)} job={{ ...job, state: 'SUCCEEDED', results: {} }} />)
  expect(html).toContain('No results available')
})

it('plots signed values from zero without turning missing bands into samples', () => {
  const profile = { ...stored, bands: [
    { name: 'a', value: -1 }, { name: 'b', value: 3 }, { name: 'c', value: null },
  ] }
  const html = renderToStaticMarkup(<ProfileView title="Selected pixel" profile={profile} />)
  expect(html).toContain('left:0%;width:25%')
  expect(html).toContain('left:25%;width:75%')
  expect(html.match(/class="band-track"/g)).toHaveLength(2)
})

it('keeps all-zero profiles readable without an invalid scale', () => {
  const profile = { ...stored, bands: [{ name: 'green', value: 0 }] }
  const html = renderToStaticMarkup(<ProfileView title="Selected pixel" profile={profile} />)
  expect(html).toContain('<dd class="mono">0</dd>')
  expect(html).not.toContain('band-track')
})

it('keeps an ambiguous layer visible without enabling a guessed source', () => {
  const broken = { ...edge, id: 'missing', source: { ...edge.source, stageId: 'unknown' } }
  const source = preparedId(job, raster, { ...definition, edges: [edge, broken] })
  const html = renderToStaticMarkup(<RasterMap item={raster} label="NDVI" source={source} />)
  expect(html).toContain(raster.previewUrl)
  expect(html).toContain('Cannot identify a single prepared raster')
  expect(html).not.toContain('Inspect pixel')
})

it('shares pending and confirmed pixels across layers while isolating prepared raster IDs', async () => {
  const inspect = inspectionSession()
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(profile)).mockResolvedValueOnce(Response.json(stored))
    .mockResolvedValueOnce(Response.json(profile)).mockResolvedValueOnce(Response.json({ ...stored, preparedRasterId: uuid(6) }))
  vi.stubGlobal('fetch', fetch)
  const first = new AbortController()
  const { signal } = new AbortController()
  const point = { longitude: 26.626, latitude: 38.321 }
  const a = inspect(uuid(2), bounds, stored.coordinate, first.signal)
  const b = inspect(uuid(2), bounds, point, signal)
  first.abort()
  await expect(a).rejects.toMatchObject({ name: 'AbortError' })
  expect(await b).toEqual({ ...stored, coordinate: point })
  expect(await inspect(uuid(2), bounds, stored.coordinate, signal)).toEqual(stored)
  expect(fetch).toHaveBeenCalledTimes(2)
  expect((await inspect(uuid(6), bounds, stored.coordinate, signal)).preparedRasterId).toBe(uuid(6))
  expect(fetch).toHaveBeenCalledTimes(4)
})

it('does not reuse a failed lookup or a mismatched pixel', async () => {
  const inspect = inspectionSession()
  const fetch = vi.fn().mockResolvedValueOnce(Response.json({}, { status: 503 }))
    .mockResolvedValueOnce(Response.json(profile)).mockResolvedValueOnce(Response.json({ ...stored, pixel: { column: 0, row: 0 } }))
    .mockResolvedValueOnce(Response.json(profile)).mockResolvedValueOnce(Response.json(stored))
  vi.stubGlobal('fetch', fetch)
  const read = () => inspect(uuid(2), bounds, stored.coordinate, new AbortController().signal)
  await expect(read()).rejects.toMatchObject({ status: 503 })
  await expect(read()).rejects.toThrow('prepared grid')
  expect(await read()).toEqual(stored)
})

it('uses the server pixel at an internal grid boundary', async () => {
  const inspect = inspectionSession()
  const coordinate = { longitude: 26.62, latitude: 38.33 }
  const fetch = vi.fn().mockResolvedValueOnce(Response.json(profile))
    .mockResolvedValueOnce(Response.json({ ...stored, coordinate }))
  vi.stubGlobal('fetch', fetch)
  const { signal } = new AbortController()
  await inspect(uuid(2), bounds, coordinate, signal)
  expect(await inspect(uuid(2), bounds, stored.coordinate, signal)).toEqual(stored)
  expect(fetch).toHaveBeenCalledTimes(2)
})

it('inverts pan and zoom in CSS pixels and ignores letterboxing and exclusive edges', () => {
  const grid = { ...bounds, west: 0, north: 3, east: 4, south: 0 }
  const viewport = { left: 50, top: 10, width: 800, height: 480 }
  const point = (x: number, y: number) => svgPoint(viewport, { x: 0, y: 0, w: 320, h: 240 }, x, y)
  expect(pointAt(grid, initialView, point(129, 10))).toBeUndefined()
  expect(pointAt(grid, initialView, point(130, 10))).toEqual({ longitude: 0, latitude: 3 })
  expect(pointAt(grid, initialView, point(770, 10))).toBeUndefined()
  expect(pointAt(grid, initialView, point(130, 490))).toBeUndefined()
  const view = moveView(grid, 2, -80, 80)
  expect(pointAt(grid, view, point(450, 250))).toEqual({ longitude: 2.5, latitude: 2 })
  expect(pointAt(bounds, initialView, { x: 1, y: 50 })).toBeUndefined()
})

it('only compares the matching job source and exact grids', () => {
  const source = { artifactId: uuid(10), type: 'SOURCE_RASTER' }
  const run = { ...job, stages: [...job.stages, stage('read', { image: source })] }
  const input = { id: 'in', source: { stageId: 'read', portName: 'image' },
    target: { stageId: 'prepare', portName: 'sourceRaster' } }
  const graph = { ...definition, edges: [edge, input] }
  expect(originalId(run, prepared.artifactId, graph)).toBe(source.artifactId)
  expect(originalId(run, prepared.artifactId, { ...graph, revision: 1 })).toBeUndefined()
  expect(originalId(run, prepared.artifactId, { ...graph, edges: [input, input] })).toBeUndefined()
  expect(sameGrid(bounds, { ...bounds })).toBe(true)
  for (const key of Object.keys(bounds)) {
    expect(sameGrid(bounds, { ...bounds, [key]: 42 })).toBe(false)
  }
})

it('escapes CSV band names, neutralizes formulas and preserves numeric signs and NoData', () => {
  const csv = pointCsv({ ...stored, bands: [
    { name: '  =1+1', value: -1 }, { name: 'a,"b"\nc', value: null }, { name: '@test', value: 0 },
  ] })
  expect(csv).toContain(`"'  =1+1",-1\r\n`)
  expect(csv).toContain('"a,""b""\nc",NoData\r\n')
  expect(csv).toContain(`"'@test",0\r\n`)
})

it('exports descriptive preview filenames and avoids role=menu on disclosure popover', async () => {
  const { ExportMenu } = await import('./LayerPanel')
  const html = renderToStaticMarkup(<ExportMenu item={raster} previewUrl={raster.previewUrl!} label="NDVI" />)
  expect(html).toContain('aria-expanded="false"')
  expect(html).not.toContain('aria-haspopup="menu"')
})

it('distinguishes narrow histogram bins, constants, missing values and zero crossings', () => {
  expect([0.1992, 0.2].map(n => histogramBoundary(n, 0.0008))).toEqual(['0.1992', '0.2'])
  expect(histogramBoundary(0.1992, 0)).toBe('0.1992')
  expect(histogramBoundary(null, 0)).toBe('NoData')
  expect([-0.01, -1e-17, 0.01].map(n => histogramBoundary(n, 0.01))).toEqual(['-0.01', '0', '0.01'])
})

import { pairChange } from './runLayers'
it('swaps occupied sides and replaces independent layers by identity', () => {
  expect(pairChange(['a','b'], 1, 'a')).toEqual(['b','a'])
  expect(pairChange(['a','b'], 0, 'c')).toEqual(['c','b'])
})

import { summaryOwner } from './selection'
it('traces a derived chain and pins a report to the exact parent port', () => {
  const copy = { ...raster, artifactId: uuid(8) }
  const run = { ...job, stages: [...job.stages, stage('second',{ result: copy })] }
  const graph = { ...definition, edges: [edge,
    { id: 'b', source: { stageId: 'compute', portName: 'result' }, target: { stageId: 'second', portName: 'in' } },
    { id: 'c', source: { stageId: 'second', portName: 'result' }, target: { stageId: 'report', portName: 'input' } },
  ] }
  expect(preparedId(run,copy,graph)).toBe(prepared.artifactId)
  expect(summaryOwner(run,graph,'report','input')).toBe(copy.artifactId)
  expect(summaryOwner(run,graph,'report','missing')).toBeUndefined()
})

import { readIndices } from './inspection'
it('limits and deduplicates pixel reads and isolates failures, wrong cells, zero and NoData', async () => {
  let active = 0
  let peak = 0
  const request = vi.fn(async (url: string) => {
    peak = Math.max(peak,++active)
    await Promise.resolve()
    active--
    if (url.includes('/a/')) throw new Error('offline')
    return Response.json({column: url.includes('/b/') ? 1 : 2,row:1,band:'NDVI',value:url.includes('/c/') ? null : 0})
  })
  vi.stubGlobal('fetch',request)
  const layers = [...'abcdeff'].map(id => ({ id, label: id }))
  const cache = new Map()
  const signal = new AbortController().signal
  const rows = await readIndices(layers, stored,signal,cache)
  expect(rows.map(row => row.cell?.value)).toEqual([undefined,undefined,null,0,0,0])
  expect(peak).toBeLessThanOrEqual(4)
  expect(request).toHaveBeenCalledTimes(6)
  await readIndices(layers,stored,signal,cache)
  expect(request).toHaveBeenCalledTimes(8)
})

import { runLayers } from './runLayers'
it('keeps aliases together and attaches a test summary only to the second copy', async () => {
  const copy = { ...raster, artifactId: uuid(8), previewUrl: '/api/artifacts/' + uuid(8) + '/preview' }
  const table = { artifactId: uuid(9), type:'TABLE' }
  const run = { ...job, results: { first:raster, alias:raster, second:copy, report:table },
    stages:[stage('prepare',{preparedRaster:prepared}),stage('compute',{result:raster}),
      stage('copy',{result:copy}),stage('report',{summary:table})] }
  const saved = { ...definition, edges:[edge,
    {...edge,id:'copy-edge',target:{stageId:'copy',portName:'raster'}},
    {id:'report-edge',source:{stageId:'copy',portName:'result'},target:{stageId:'report',portName:'input'}},
  ] }
  const base = {...raster,...prepared,previewUrl:'/api/artifacts/' + prepared.artifactId + '/preview'}
  vi.stubGlobal('fetch',vi.fn(async (url:string) =>
    Response.json([base,raster,copy].find(item => url.endsWith(item.artifactId)))))
  const result = await runLayers(run,saved,new AbortController().signal,{second:'Water 2'})
  expect(result.errors).toEqual([])
  expect(result.layers.map(layer => [layer.label, layer.reports])).toEqual([
    ['first',[]],['Water 2',['report']],['Prepared image',[]],
  ])
})

it('keeps quality with the producing reader across two preparations and rejects an unrelated grid', async () => {
  const raw = { ...raster, artifactId: uuid(10), type: 'SOURCE_RASTER', previewUrl: null,
    quality: { NDVI: { selected: 10, valid: 10, outside: 2, counts: [10,2], rule: 'test',
      legend: ['Valid','Outside'].map(label => ({label,color:'#556677'})) } } }
  const run = { ...job, stages: [...job.stages,stage('read',{image:raw})] }
  const links = ['prepare','other'].map(id => ({ id: 'in-' + id, source: {stageId:'read',portName:'image'},
    target: {stageId:id,portName:'sourceRaster'} }))
  const graph = { ...definition, edges:[edge,...links] }
  const index = { ...raster, raster:{...bounds,bandNames:['NDVI']} }
  const bases = [prepared,job.stages[0].outputs.preparedRaster].map(p => ({ ...raster,...p,
    previewUrl:'/api/artifacts/' + p.artifactId + '/preview' }))
  vi.stubGlobal('fetch',vi.fn(async (url:string) =>
    Response.json([raw,index,...bases].find(item => url.endsWith(item.artifactId)))))
  const findMask = async () => (await runLayers(run,graph,new AbortController().signal)).layers
    .find(l => l.item.artifactId === raster.artifactId)?.mask
  expect(await findMask()).toEqual({raw:raw.artifactId,index:'NDVI',summary:raw.quality.NDVI})
  raw.raster = { ...bounds, width: 6, height: 2 }
  expect(await findMask()).toBeUndefined()
})

import { layerBox, visibleWindow } from './selection'
import { stopsFor, sampleRgb } from './lut'
import { outputLabel } from '../workflow/outputLabels'

it('uses each native grid for clicks and zoom even with unequal crop extents', () => {
  const fine = { srid: 32635, west: 10, north: 610, east: 610, south: 10, width: 60, height: 60 }
  const coarse = { ...fine, west: 0, north: 620, east: 620, south: 0, width: 31, height: 31 }
  const cursor = { x: 162, y: 118 }
  expect(pointAt(fine, initialView, cursor)).toEqual({ column: 30, row: 29 })
  expect(pointAt(coarse, initialView, cursor, fine)).toEqual({ column: 15, row: 15 })
  expect(layerBox(coarse, fine)).toEqual({ x: 36, y: -4, w: 248, h: 248 })
  expect(visibleWindow(coarse, initialView, fine)).toEqual({column: 0, row: 0, width: 31, height: 31})
  expect(visibleWindow(coarse, { zoom: 4, dx: 0, dy: 0 }, fine)).toEqual({column: 11, row: 11, width: 9, height: 9})
})

it.each(['NBR', 'NDMI'])('keeps the measured %s name and a distinct diverging ramp', index => {
  expect(outputLabel('ndvi-2', index)).toBe(index + ' 2')
  expect(outputLabel('map', index, 'Urla')).toBe(index + ' · Urla')
  const scale = stopsFor(index, 'lut')
  expect(scale).not.toEqual(stopsFor(index, 'gray'))
  expect(scale).not.toEqual(stopsFor(index === 'NBR' ? 'NDMI' : 'NBR', 'lut'))
  expect(Math.min(...sampleRgb(scale, 0.5))).toBeGreaterThan(220)
})

import { validThresholdReport, type ThresholdReport } from '../api/threshold'
import { ThresholdPanel } from './ThresholdPanel'

const region = { epsg: 32635, west: 465320, south: 4238420, east: 465420, north: 4238520, fullScene: false }
const report: ThresholdReport = {
  schemaVersion: 1, comparison: 'GT', threshold: 0.3, index: 'NDVI',
  jobId: job.jobId, sourceArtifactId: uuid(12), cellAreaM2: 100, undefinedReason: null,
  grid: { ...region, srid: region.epsg, noData: -1e10, width: 10, height: 10, bandNames: ['NDVI'] }, selection: region,
  area: { selectedCells: 100, outsideCells: 0, invalidCells: 20, validCells: 80, aboveCells: 40,
    validHectares: .8, aboveHectares: .4, percentOfValid: 50 },
}

it('checks schema, units, count conservation, denominator and undefined percentages', () => {
  const { grid, area } = report
  expect(validThresholdReport(report)).toBe(true)
  expect(validThresholdReport({ ...report, grid: { ...grid, srid: 4326 } })).toBe(false)
  expect(validThresholdReport({ ...report, threshold: Infinity })).toBe(false)
  expect(validThresholdReport({ ...report, cellAreaM2: 400 })).toBe(false)
  expect(validThresholdReport({ ...report, area: { ...area, outsideCells: 1 } })).toBe(false)
  expect(validThresholdReport({ ...report, area: { ...area, percentOfValid: 40 } })).toBe(false)
  expect(validThresholdReport({ ...report, area: { ...area, aboveHectares: .41 } })).toBe(false)
  const none = { ...report, area: { ...area, aboveCells: 0, aboveHectares: 0, percentOfValid: 0 } }
  const empty: ThresholdReport = { ...none, undefinedReason: 'NO_VALID_CELLS',
    area: { ...none.area, invalidCells: 100, validCells: 0, validHectares: 0, percentOfValid: null } }
  expect(validThresholdReport(none)).toBe(true)
  expect(validThresholdReport(empty)).toBe(true)
  expect(validThresholdReport({ ...empty, undefinedReason: null })).toBe(false)
  expect(validThresholdReport({ ...empty, area: { ...empty.area, percentOfValid: 0 } })).toBe(false)
  const panel = (data: ThresholdReport) => renderToStaticMarkup(<ThresholdPanel report={data} name="A" />)
  expect(panel(report)).toContain('50% of 0.80 ha valid area')
  expect(panel(none)).toContain('0% of 0.80 ha')
  expect(panel(empty)).toContain('Percentage undefined. No valid NDVI cells')
  expect(panel(empty)).not.toContain('0%')
})

it('rejects a report that treats zero as NoData or omits the native sentinel', () => {
  for (const noData of [undefined, null, 0, -9999]) {
    const data = { ...report, grid: { ...report.grid, noData } }
    expect(validThresholdReport(data)).toBe(false)
  }
})

it('checks the requested edges against native centres without snapping the original selection', () => {
  const selected = (change: Partial<typeof report.selection>) => validThresholdReport({
    ...report, selection: { ...report.selection, ...change },
  })
  expect(selected({ west: 465325, east: 465415 })).toBe(true)
  expect(selected({ west: 465326 })).toBe(false)
  expect(selected({ east: 465425 })).toBe(false)
  expect(selected({ north: 4238516, fullScene: true })).toBe(false)
  expect(selected({ polygon: '' })).toBe(false)
  expect(selected({ polygon: '465320 4238420,465420 4238420,465320 4238421' })).toBe(false)
})

it('resolves repeated report stages only to the exact job, raster, threshold and selection', async () => {
  const source = (n: number, type = raster.type): Metadata => ({ ...raster, type, artifactId: uuid(n), raster: report.grid,
    previewUrl: '/api/artifacts/' + uuid(n) + '/preview' })
  const raw = source(9, 'SOURCE_RASTER')
  const prep = source(10, 'PREPARED_RASTER')
  const a = source(11), b = source(12)
  const outputs = [13,14].map(id => ({ type: 'THRESHOLD_REPORT', artifactId: uuid(id), raster: null, previewUrl: null,
    thresholdReportUrl: '/api/artifacts/' + uuid(id) + '/threshold-report' }))
  const run = { ...job, results: { a, b, estimate: outputs[0], second: outputs[1] }, stages: [
    stage('read', { sourceRaster: raw }), stage('prepare', { preparedRaster: prep }),
    stage('first', { result: a }), stage('second', { result: b }),
    stage('r1', { report: outputs[0] }), stage('r2', { report: outputs[1] }),
  ] }
  const connect = (from: string, port: string, to: string, input: string) => ({
    id: from + '-' + to, source: { stageId: from, portName: port }, target: { stageId: to, portName: input },
  })
  const graph: Definition = { ...definition, stages: [
    { id: 'read', category: 'DATA_INGESTOR', reference: { kind: 'plugin', id: { value: 'sentinel2-l2a' } }, parameters: region },
    ...['r1', 'r2'].map(id => ({ id, category: 'ANALYSIS_TOOL' as const,
      reference: { kind: 'plugin' as const, id: { value: 'threshold-area' } }, parameters: { threshold: .3 } })),
  ], edges: [connect('read', 'sourceRaster', 'prepare', 'sourceRaster'),
    ...['first','second'].map(id => connect('prepare','preparedRaster',id,'raster')),
    ...['r1','r2'].map(id => connect('second','result',id,'index'))] }
  let response: unknown = report
  vi.stubGlobal('fetch',vi.fn(async (url:string) => Response.json(
    url.endsWith('/threshold-report') ? response : [raw,prep,a,b,...outputs].find(o => url.endsWith(o.artifactId)))))
  const loadReports = () => runLayers(run,graph,new AbortController().signal,{ estimate: 'Field' })
  const result = await loadReports()
  expect(result.errors).toEqual([])
  expect(result.layers.find(layer => layer.item.artifactId === a.artifactId)?.thresholds).toBeUndefined()
  expect(result.layers.find(layer => layer.item.artifactId === b.artifactId)?.thresholds?.map(r => r.name))
    .toEqual(['Field','second'])
  for (const mismatch of [{ jobId: uuid(40) }, { sourceArtifactId: a.artifactId }, { threshold: .30000000000000004 },
    { selection: { ...region, west: 465321 } }, { comparison: 'GE' }, { schemaVersion: 2 }]) {
    response = { ...report, ...mismatch }
    const broken = await loadReports()
    expect(broken.errors.sort()).toEqual(['r1','r2'])
    expect(broken.layers).toHaveLength(4)
    expect(broken.layers.some(layer => layer.thresholds)).toBe(false)
  }
})

import { pairedProfile } from './inspection'

it('exports both calibrated observations only for a matched pixel', () => {
  const pair = { before: stored.preparedRasterId, after: uuid(45), start: '2025-05-26', end: '2025-06-15' }
  const profiles = new Map([[pair.before, stored]])
  expect(pairedProfile(pair, profiles)).toBeUndefined()
  profiles.set(pair.after, { ...stored, preparedRasterId: pair.after, pixel: { column: 3, row: 1 } })
  expect(pairedProfile(pair, profiles)).toBeUndefined()
  profiles.set(pair.after, { ...stored, preparedRasterId: pair.after })
  const csv = pointCsv(pairedProfile(pair, profiles)!)
  expect(csv).toContain('"2025-05-26 green",0')
  expect(csv).toContain('"2025-06-15 red",NoData')
})

it('checks subtraction order and permits a clipped full scene for a dated report', () => {
  const dates = { before: '2025-05-26', after: '2025-06-15', beforeProduct: 'a', afterProduct: 'b',
    role: 'difference' as const, order: 'before - after' as const }
  const grid = { ...report.grid, dates, bandNames: ['dNBR'] }
  const change = { ...report, index: 'dNBR' as const, grid,
    selection: { ...region, east: region.east + 500, fullScene: true } }
  expect(validThresholdReport(change)).toBe(true)
  expect(validThresholdReport({ ...change, grid: { ...grid, dates: { ...dates, order: 'after - before' } } })).toBe(false)
  expect(validThresholdReport({ ...change, grid: { ...grid, dates: undefined } })).toBe(false)
})
