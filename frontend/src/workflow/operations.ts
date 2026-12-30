import type { Catalogue, Operation, Plugin } from '../api/platform'
import type { Detail } from '../api/library'

export type Choice = Operation & { key: string, plugin: Plugin, input: string, output: string }
export const areaKey = 'threshold-area/area'

export function operations(catalogue: Catalogue): Choice[] {
  return catalogue.plugins.flatMap(plugin => {
    const defaultOperations: Operation[] = plugin.id === 'band-math' ? ['NDVI','NDWI'].map(operationId => ({
      operationId, label: operationId === 'NDVI' ? 'NDVI · Vegetation' : 'NDWI · Surface water',
      preset: { operation: operationId }, basic: true, requiredBands: [], inputPort: 'raster',
      outputPort: 'result', displayType: 'INDEX',
    })) : []
    return (plugin.operations ?? defaultOperations).map(op => ({
      ...op, plugin, key: plugin.id + '/' + op.operationId,
      input: plugin.ports.find(p => p.direction === 'INPUT' && p.name === op.inputPort)?.type ?? '',
      output: plugin.ports.find(p => p.direction === 'OUTPUT' && p.name === op.outputPort)?.type ?? '',
    }))
  })
}

export function reason(detail: Detail, op: Choice) {
  const supported = detail.supportedOperations ?? detail.analyses.map(a => 'band-math/' + a)
  return supported.includes(op.key) ? undefined :
    detail.operationReasons?.[op.key] ?? detail.reasons[op.operationId as keyof Detail['reasons']] ?? 'Operation unavailable.'
}

export function sources(catalogue: Catalogue, op: Choice, selected: string[]) {
  return operations(catalogue).filter(parent => selected.includes(parent.key) && parent.key !== op.key &&
    catalogue.compatibility.some(c => c.compatible && c.source === parent.output && c.target === op.input))
}

export function selections(catalogue: Catalogue, selected: string[], inputs: Record<string,string>, threshold?: number) {
  const choices = operations(catalogue)
  return selected.flatMap(key => {
    const op = choices.find(item => item.key === key && item.basic)
    if (!op || key === areaKey && !Number.isFinite(threshold)) return []
    const parents = sources(catalogue, op, selected)
    const parent = op.input === 'PREPARED_RASTER' ? undefined :
      parents.find(item => item.key === inputs[key]) ?? (inputs[key] === undefined && parents.length === 1 ? parents[0] : undefined)
    if (!parent && op.input !== 'PREPARED_RASTER') return []
    return [{ pluginId: op.plugin.id, operationId: op.operationId, settings: key === areaKey && threshold !== undefined ? { threshold } : op.preset,
      inputOperation: parent?.key, inputPort: parent?.outputPort }]
  })
}
