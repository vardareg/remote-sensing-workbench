import type { Provider } from '../api/platform'

export function compatible(providers: Provider[], uploads: string[]) {
  return providers.filter(p => uploads.every(type => (p.supportedUploads ?? ['UPLOADED_GEOTIFF']).includes(type)))
}

export function providerOptions(providers: Provider[], capability: string) {
  const matching = providers.filter(provider => provider.capability === capability)
  const fallback = matching.find(provider => provider.defaultProvider)
  return [
    { value: '', label: `Default (${fallback?.displayName ?? 'None'})`, provider: fallback },
    ...matching.map(provider => ({
      value: provider.id, label: provider.displayName, provider,
    })),
  ]
}

export function ProjectRunForm({ providers, capability, choice, change, run, disabled, guided, uploads, readOnly }: {
  providers: Provider[], capability?: string, choice: string, change: (name: string) => void,
  run: () => void, disabled: boolean, guided: boolean, uploads: string[], readOnly: boolean
}) {
  const options = capability ? providerOptions(providers, capability) : []
  const selected = options.find(option => option.value === choice)
  const suggestions = providers.filter(p => p.ready && p.capability === capability
    && uploads.every(type => p.recommendations?.includes(type)))
  const suggested = guided && uploads.length > 0 && suggestions.length === 1 ? suggestions[0] : undefined
  return (
    <>
      {capability && !readOnly && (
        <label className="inline-engine">
          Engine
          <select name="processingEngine" value={choice} onChange={event => change(event.target.value)}>
            {!selected && <option disabled value={choice}>Unavailable</option>}
            {options.filter(o => o.provider || !choice).map(option => (
              <option key={option.value} value={option.value} disabled={!option.provider?.ready}>
                {option.provider ? option.label : 'Choose an engine'}
                {suggested && option.value === suggested.id ? ' · Recommended' : ''}
              </option>
            ))}
          </select>
        </label>
      )}
      {!guided && (
        <button type="button" className="primary"
          disabled={disabled || (!!capability && !selected?.provider?.ready)}
          onClick={run}>
          Run analysis
        </button>
      )}
    </>
  )
}
