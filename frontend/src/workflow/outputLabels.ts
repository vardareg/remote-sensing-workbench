import type { Definition } from '../api/pipelines'

const indexName = /^(NDVI|NDWI|NDMI|NBR)(?:[- ](\d+))?$/i

export function labelKey(value: string) {
  return value.normalize('NFKC').trim().replace(/\s+/g, ' ').toLowerCase()
}

export function fileStem(value: string) {
  return labelKey(value).replace(/i\u0307/g, 'i').replace(/[^\p{L}\p{N}]+/gu, '-').replace(/^-|-$/g, '') || 'layer'
}

// Aliases identify the saved result. The operation (or the measured band on
// completed runs) is authoritative even when an old copy still says NDVI 2.
export function outputLabel(alias: string, band?: string, custom?: string) {
  const index = band?.toUpperCase()
  const match = indexName.exec(alias)
  const inferred = match ? match[1].toUpperCase() + (match[2] ? ' ' + match[2] : '') : alias
  const title = custom?.trim()
  if (!index || !indexName.test(index)) return title || inferred
  if (match && (!title || title === inferred)) return index + (match[2] ? ' ' + match[2] : '')
  const name = title || alias
  return indexName.exec(name)?.[1].toUpperCase() === index ? name : index + ' · ' + name
}

export function draftLabels(document: Pick<Definition, 'results' | 'stages'>, labels: Record<string, string>) {
  const operations = new Map(document.stages.map(stage => [stage.id, stage.parameters.operation]))
  const display = new Map<string, string>()
  const conflicts = new Set<string>()
  const owners = new Map<string, string>()
  for (const { name, source } of document.results) {
    const operation = operations.get(source.stageId)
    const custom = Object.hasOwn(labels, name) ? labels[name] : undefined
    const title = outputLabel(name, typeof operation === 'string' ? operation : undefined, custom)
    display.set(name, title)
    for (const key of [labelKey(custom || title), fileStem(title)]) {
      const previous = owners.get(key)
      if (previous && previous !== name) {
        conflicts.add(previous)
        conflicts.add(name)
      }
      if (['original', 'prepared image', 'prepared-image'].includes(key)) conflicts.add(name)
      owners.set(key, name)
    }
  }
  return { display, conflicts }
}

// Resolve old ambiguous snapshots deterministically, after sorting layers.
// Reserve source names even when one preview has failed to load.
export function distinguishLabels(layers: { label: string, stageId: string, item: { type: string } }[]) {
  const reserved = ['original', 'prepared-image']
  const used = new Set<string>()
  for (const layer of layers) {
    const base = layer.label
    if (layer.item.type === 'DERIVED_RASTER' && reserved.includes(fileStem(base))) used.add(fileStem(base))
    if (used.has(fileStem(base))) layer.label = base + ' · ' + layer.stageId
    for (let i = 2; used.has(fileStem(layer.label)); i++) layer.label = base + ' · ' + layer.stageId + ' ' + i
    used.add(fileStem(layer.label))
  }
}
