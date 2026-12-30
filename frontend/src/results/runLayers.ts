import { differenceName } from '../workflow/dates'
import type { Mask } from '../api/quality'
import { getThresholdReport, type ThresholdReport } from '../api/threshold'
import { regionKeys } from '../workflow/region'
import type { Job } from '../api/jobs'
import type { Definition } from '../api/pipelines'
import { distinguishLabels, outputLabel } from '../workflow/outputLabels'
import { cellSize, expand, type Metadata } from '../api/results'
import { originalId, preparedId, sameGrid, summaryOwner } from './selection'

export type RunLayer = {
  item: Metadata
  source?: string
  pair?: { before: string, after: string, start: string, end: string }
  rank?: string
  trio?: { index: string, ids: string[], metres: number }
  area?: string
  mask?: Mask
  label: string
  stageId: string
  port: string
  name: string
  reports: string[]
  thresholds?: { name: string, id: string, report: ThresholdReport }[]
}

export async function runLayers(job: Job, graph: Definition, signal: AbortSignal, labels: Record<string,string> = {},
  inputIds: Record<string,string> = {}) {
  const outputs = job.stages.flatMap(stage => Object.entries(stage.outputs)
    .map(([port, output]) => ({ stageId: stage.stageId, port, output })))
  const unique = new Map(outputs.filter(({output}) => output.type.endsWith('_RASTER'))
    .map(entry => [entry.output.artifactId, entry]))
  const reports = new Map<string,string[]>()
  for (const entry of outputs) {
    if (entry.output.type !== 'TABLE') continue
    const inputs = graph.edges.filter(edge => edge.target.stageId === entry.stageId)
    if (inputs.length !== 1) continue
    const owner = summaryOwner(job,graph,entry.stageId,inputs[0].target.portName)
    if (owner) reports.set(owner,[...reports.get(owner) ?? [],entry.stageId])
  }
  const layers: RunLayer[] = []
  const errors: string[] = []
  const thresholdReads = outputs.filter(entry => entry.output.type === 'THRESHOLD_REPORT')
    .map(async ({ output, stageId, port }) => {
      try {
        const owner = summaryOwner(job, graph, stageId, 'index')
        const stage = graph.stages.find(s => s.id === stageId)
        if (!owner || stage?.reference.id.value !== 'threshold-area' || port !== 'report') throw new Error()
        const { THRESHOLD_REPORT: meta } = await expand(output, signal)
        const report = await getThresholdReport(meta.thresholdReportUrl!, signal)
        if (report.jobId !== job.jobId || report.sourceArtifactId !== owner
          || report.threshold !== stage.parameters.threshold) throw new Error()
        const id = output.artifactId
        const alias = Object.keys(job.results).find(key => job.results[key].artifactId === id)
        const name = alias && Object.hasOwn(labels, alias) ? labels[alias] : alias ?? stageId
        return { name, id, report, stageId }
      } catch {
        signal.throwIfAborted()
        errors.push(stageId)
      }
    })
  await Promise.all([...unique.values()].map(async ({ stageId, port, output }) => {
    try {
      const item = (await expand(output, signal))[output.type]
      if (!item.raster) return
      const name = Object.keys(job.results).find(key => job.results[key].artifactId === output.artifactId) ?? stageId
      const label = item.type === 'SOURCE_RASTER' ? 'Original' :
        item.type === 'PREPARED_RASTER' ? 'Prepared image' : outputLabel(name, item.raster.bandNames?.[0],
          Object.hasOwn(labels, name) ? labels[name] : undefined)
      layers.push({ item, label, stageId, port, name, reports: reports.get(item.artifactId) ?? [], source: preparedId(job, output, graph) })
    } catch {
      signal.throwIfAborted()
      errors.push(stageId)
    }
  }))
  // One original may feed several preparation stages. Trace each index upstream,
  // independently of the unique preparation required to inspect Original itself.
  const byId = new Map(layers.map(layer => [layer.item.artifactId, layer.item]))
  const originals = new Map(layers.filter(l => l.item.type === 'PREPARED_RASTER')
    .map(l => [l.item.artifactId, originalId(job, l.item.artifactId, graph)]))
  for (const layer of layers) {
    const bases = layers.filter(base => base.item.type === 'PREPARED_RASTER'
      && sameGrid(base.item.raster!, layer.item.raster!) && (layer.item.type === 'SOURCE_RASTER'
        ? originals.get(base.item.artifactId) === layer.item.artifactId
        : layer.source === base.item.artifactId))
    layer.source = bases.length === 1 ? bases[0].item.artifactId : undefined
    if (layer.source) {
      const raw = byId.get(originals.get(layer.source) ?? '')
      const reader = raw && layers.find(l => l.item === raw)?.stageId
      const stage = graph.stages.find(s => s.id === reader)
      const input = graph.inputs.find(i => i.target.stageId === reader && i.type === 'UPLOADED_PRODUCT')
      const id = input && inputIds[input.name]
      if (stage && id && stage.reference.id.value === 'sentinel2-l2a') {
        // Never compare different uploads or polygons just because their bounding boxes match.
        layer.area = JSON.stringify([id, layer.item.raster!.srid, Object.entries(stage.parameters).sort()])
      }
    }
    if (!layer.source || layer.item.type !== 'DERIVED_RASTER') continue
    const original = originals.get(layer.source)
    const raw = original && byId.get(original)
    const index = layer.item.raster?.bandNames?.[0]
    if (raw && index && raw.quality?.[index] && sameGrid(raw.raster!, layer.item.raster!)) {
      layer.mask = { raw: raw.artifactId, index, summary: raw.quality[index] }
    }
  }
  // Follow named ports back to the actual producers, including in manually assembled graphs.
  for (const change of layers) {
    const dates = change.item.raster?.dates
    if (dates?.role !== 'difference') continue
    const parents = ['before', 'after'].map(role => {
      const edge = graph.edges.find(e => e.target.stageId === change.stageId && e.target.portName === role)
      return layers.find(l => l.stageId === edge?.source.stageId && l.port === edge.source.portName)
    })
    const [before, after] = parents
    if (!before?.source || !after?.source || before.source === after.source
      || before.item.raster?.dates?.role !== 'before' || after.item.raster?.dates?.role !== 'after'
      || !sameGrid(before.item.raster, change.item.raster!) || !sameGrid(after.item.raster, change.item.raster!)) {
      errors.push(change.stageId)
      continue
    }
    // A difference uses the earlier reference grid. Keep both preparation IDs for inspection.
    change.source = before.source
    const pair = { before: before.source, after: after.source, start: dates.before, end: dates.after }
    const index = before.item.raster.bandNames![0]
    change.trio = { index, ids: [before, after, change].map(l => l.item.artifactId), metres: cellSize(change.item.raster!) }
    const area = JSON.stringify([dates.beforeProduct, dates.afterProduct,
      graph.stages.find(s => s.id === layers.find(l => l.item.artifactId === originals.get(pair.before))?.stageId)?.parameters])
    for (const [i, layer] of [before, after, change].entries()) {
      const custom = Object.hasOwn(labels, layer.name) ? labels[layer.name] : ''
      const label = i === 2 ? differenceName(index) + ' · ' + dates.order.replace(' - ', ' − ') :
        index + (i ? ' · After ' + dates.after : ' · Before ' + dates.before)
      layer.label = custom ? custom + ' · ' + label : label
      layer.rank = String(['NDVI', 'NDWI', 'NDMI', 'NBR'].indexOf(index)) + i
      layer.area = area
      layer.pair = pair
    }
    for (const id of [pair.before, pair.after]) {
      for (const layer of layers.filter(l => l.source === id && l.item.type !== 'DERIVED_RASTER')) {
        layer.pair = pair
        layer.area = area
        layer.label = (layer.item.type === 'SOURCE_RASTER' ? 'Original' : 'Prepared') +
          (id === pair.before ? ' · Before ' + dates.before : ' · After ' + dates.after)
      }
    }
  }
  // Resolve in graph order. Repeated index and report stages can have identical labels and thresholds.
  for (const entry of await Promise.all(thresholdReads)) {
    if (!entry) continue
    const { report, stageId } = entry
    const layer = layers.find(l => l.item.artifactId === report.sourceArtifactId)
    const original = layer?.source && originals.get(layer.source)
    const reader = layers.find(l => l.item.artifactId === original)?.stageId
    const area = graph.stages.find(s => s.id === reader)?.parameters
    const quality = layer?.mask?.summary
    if (layer?.item.type !== 'DERIVED_RASTER' || !layer.item.raster || !sameGrid(layer.item.raster, report.grid)
      || layer.item.raster.noData !== report.grid.noData || layer.item.raster.bandNames?.[0] !== report.index
      || JSON.stringify(Object.entries(layer.item.raster.dates ?? {}).sort()) !== JSON.stringify(Object.entries(report.grid.dates ?? {}).sort())
      || layer.item.jointValid !== undefined && layer.item.jointValid !== report.area.validCells
      || !area || !regionKeys.every(k => area[k] === report.selection[k])
      || area.polygon !== report.selection.polygon || (area.fullScene ?? false) !== report.selection.fullScene
      || quality && (quality.valid !== report.area.validCells || quality.selected !== report.area.selectedCells)) {
      errors.push(stageId)
      continue
    }
    layer.thresholds ??= []
    layer.thresholds.push(entry)
  }
  if (new Set(layers.map(l => l.item.raster!.srid === 4326 ? 0 : cellSize(l.item.raster!))).size > 1) {
    for (const layer of layers) {
      if (layer.item.raster!.srid !== 4326) layer.label += ' · ' + cellSize(layer.item.raster!) + ' m'
    }
  }
  const order = layers.some(layer => layer.pair)
    ? ['DERIVED_RASTER', 'SOURCE_RASTER', 'PREPARED_RASTER']
    : ['SOURCE_RASTER', 'DERIVED_RASTER', 'PREPARED_RASTER']
  layers.sort((a,b) => order.indexOf(a.item.type) - order.indexOf(b.item.type) || (a.rank ?? a.name).localeCompare(b.rank ?? b.name))
  distinguishLabels(layers)
  return { layers: layers.filter(layer => layer.item.previewUrl), errors }
}

export function pairChange(pair: [string,string], side: number, id: string): [string,string] {
  if (pair[1-side] === id) return [pair[1],pair[0]]
  return side === 0 ? [id,pair[1]] : [pair[0],id]
}
