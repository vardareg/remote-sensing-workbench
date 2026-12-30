export type Value = string | number | boolean
export type Parameter = {
  type: 'INTEGER' | 'NUMBER' | 'STRING' | 'BOOLEAN'
  required: boolean
  allowedValues: Value[]
  defaultValue: Value | null
  minimum: number | null
  maximum: number | null
}

export type Port = {
  name: string
  direction: 'INPUT' | 'OUTPUT'
  type: string
  required: boolean
  requiredIndex?: string | null
}

export type Contract = {
  id: string
  category: 'DATA_INGESTOR' | 'PROCESSING_ENGINE' | 'ANALYSIS_TOOL'
  ports: Port[]
  parameterSchema: Record<string, Parameter>
}

export type Operation = {
  operationId: string
  label: string
  preset: Record<string, Value>
  basic: boolean
  requiredBands: string[]
  inputPort: string
  outputPort: string
  displayType: string
}

export type Plugin = Contract & {
  operations?: Operation[]
  displayName: string
  description: string
  version: string
}

export type Compatibility = { source: string, target: string, compatible: boolean }
export type Provider = {
  id: string
  displayName: string
  version: string
  capability: string
  ready: boolean
  reason: string | null
  defaultProvider: boolean
  supportedUploads?: string[]
  recommendations?: string[]
}
export type Catalogue = {
  plugins: Plugin[]
  capabilities: Contract[]
  compatibility: Compatibility[]
  providers: Provider[]
  unavailableReaders?: Record<string, string>
}
export type Upload = { artifactId: string, type: 'UPLOADED_GEOTIFF' }

export class ApiError extends Error {
  status: number
  body: unknown

  constructor(status: number, message: string, body: unknown) {
    super(message)
    this.status = status
    this.body = body
  }
}

export async function request<T>(path: string, options: RequestInit, valid: (data: T) => boolean): Promise<T> {
  let response: Response
  try {
    response = await fetch(path, options)
  } catch (error) {
    if (options.signal?.aborted) throw error
    throw new Error('Cannot reach the server. Check your connection and try again.')
  }

  const data = await response.json().catch(() => null)
  if (!response.ok) {
    const message = [data?.detail, data?.message, data?.error, data?.title]
      .find(value => typeof value === 'string' && value.trim())
    throw new ApiError(response.status, `HTTP ${response.status} · ${message || response.statusText || 'Request failed'}`, data)
  }
  if (!data || !valid(data)) throw new Error('Unexpected response from the server.')
  return data
}

function hasText(value: unknown) {
  return typeof value === 'string' && value.trim().length > 0
}

function isValue(value: unknown) {
  return typeof value === 'string' || typeof value === 'boolean' || Number.isFinite(value)
}

function isContract(contract: Contract) {
  return contract && hasText(contract.id)
    && ['DATA_INGESTOR', 'PROCESSING_ENGINE', 'ANALYSIS_TOOL'].includes(contract.category)
    && Array.isArray(contract.ports) && contract.ports.every(port =>
      port && hasText(port.name) && hasText(port.type)
      && (port.requiredIndex == null || hasText(port.requiredIndex))
      && ['INPUT', 'OUTPUT'].includes(port.direction) && typeof port.required === 'boolean',
    )
    && contract.parameterSchema && typeof contract.parameterSchema === 'object'
    && !Array.isArray(contract.parameterSchema)
    && Object.values(contract.parameterSchema).every(field =>
      field && hasText(field.type)
      && typeof field.required === 'boolean' && Array.isArray(field.allowedValues)
      && field.allowedValues.every(isValue)
      && (field.defaultValue === null || isValue(field.defaultValue))
      && (field.minimum === null || Number.isFinite(field.minimum))
      && (field.maximum === null || Number.isFinite(field.maximum)),
    )
}

export function getCatalogue(signal?: AbortSignal) {
  return request<Catalogue>('/api/catalogue', { signal }, data =>
    Array.isArray(data.plugins) && data.plugins.every(plugin =>
      isContract(plugin) && hasText(plugin.displayName) && hasText(plugin.version)
      && typeof plugin.description === 'string'
      && (plugin.operations === undefined || Array.isArray(plugin.operations) && plugin.operations.every(op =>
        op && [op.operationId, op.label, op.inputPort, op.outputPort, op.displayType].every(hasText)
        && typeof op.basic === 'boolean' && Array.isArray(op.requiredBands) && op.requiredBands.every(hasText)
        && op.preset && typeof op.preset === 'object' && !Array.isArray(op.preset) && Object.values(op.preset).every(isValue)
        && plugin.ports.some(p => p.direction === 'INPUT' && p.name === op.inputPort)
        && plugin.ports.some(p => p.direction === 'OUTPUT' && p.name === op.outputPort)))
    ) && Array.isArray(data.capabilities) && data.capabilities.every(isContract)
    && Array.isArray(data.providers) && data.providers.every(provider =>
      provider && hasText(provider.id) && hasText(provider.displayName) && hasText(provider.version)
      && hasText(provider.capability) && typeof provider.ready === 'boolean'
      && typeof provider.defaultProvider === 'boolean'
      && [provider.supportedUploads, provider.recommendations].every(list =>
        list === undefined || Array.isArray(list) && list.every(hasText))
      && (provider.reason === null || typeof provider.reason === 'string'),
    )
    && Array.isArray(data.compatibility) && data.compatibility.every(item =>
      item && hasText(item.source) && hasText(item.target) && typeof item.compatible === 'boolean',
    ),
  )
}

export function uploadFile(file: File, signal?: AbortSignal) {
  const body = new FormData()
  body.append('file', file)
  return request<Upload>('/api/uploads', { method: 'POST', body, signal }, data =>
    hasText(data.artifactId) && data.type === 'UPLOADED_GEOTIFF',
  )
}
