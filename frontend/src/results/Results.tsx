import { createContext, lazy, Suspense, useCallback, useContext, useEffect, useMemo, useState } from 'react'
import type { Job, Output } from '../api/jobs'
import { load, type Definition } from '../api/pipelines'
import { getProfile, type Metadata } from '../api/results'
import { geoTiffUrl, runDetail, type RunDetail } from '../api/runs'
import { Resource, useResource } from '../Resource'
import { createExpansionCache } from './expansionCache'
import { ProfileView } from './ProfileView'
import { bundleShortcut, originalId, preparedId, resultBundles, resultList, sameGrid } from './selection'
import { runLayers, type RunLayer } from './runLayers'
import './results.css'

const RasterMap = lazy(async () => ({ default: (await import('./RasterMap')).RasterMap }))

const ExpansionContext = createContext<ReturnType<typeof createExpansionCache> | null>(null)

function useExpansion(output: Output) {
  const cache = useContext(ExpansionContext)!
  const read = useCallback((signal: AbortSignal) => cache.read(output, signal), [cache, output])
  return useResource(read)
}

function StoredProfile({ url }: { url: string }) {
  const read = useCallback((signal: AbortSignal) => getProfile(url, signal), [url])
  const resource = useResource(read)
  return (
    <div className="stored-profile-wrap">
      <Resource label="stored profile" {...resource}>
        {profile => <ProfileView title="Saved spectral profile" profile={profile} />}
      </Resource>
    </div>
  )
}

function RunTitle({ project, job, checked }: ResultsProps) {
  const read = useCallback(async (signal: AbortSignal) => {
    const [detail, graph] = await Promise.all([
      checked ?? runDetail(project, job.jobId, signal),
      load(job.pipelineId, job.revision, signal),
    ])
    if (detail.revision !== job.revision) throw new Error('Run version mismatch.')
    return { name: graph.name, files: Object.values(detail.inputNames) }
  }, [project, job, checked])
  const resource = useResource(read)
  return (
    <Resource label="run details" {...resource}>
      {data => <small className="run-subtitle">{data.name}: {data.files.join(', ')}</small>}
    </Resource>
  )
}

function rasterLabel(item: Metadata, name: string) {
  if (item.type === 'DERIVED_RASTER') return item.raster?.bandNames?.[0] || 'Derived raster'
  return item.type === 'PREPARED_RASTER' && name === 'image-preview' ? 'Prepared image' : name.toUpperCase()
}

function DerivedOption({ output, index }: { output: Output, index: number }) {
  const { result } = useExpansion(output)
  const band = result.status === 'ready' && result.data.DERIVED_RASTER.raster?.bandNames?.[0]
  return (
    <option value={index}>
      {band === 'NDVI' ? 'Vegetation (NDVI)' : band === 'NDWI' ? 'Water (NDWI)' : band || `Derived raster ${index + 1}`}
    </option>
  )
}

function ResultLayer({ project, job, name, item, definition, loading }: {
  project: string, job: Job, name: string, item: Metadata, definition?: Definition, loading: boolean
}) {
  const cache = useContext(ExpansionContext)!
  const prepared = preparedId(job, item, definition)
  const read = useCallback(async (signal: AbortSignal) => {
    if (!prepared || !definition || !item.raster) return
    const grid = item.raster
    const base = prepared === item.artifactId ? item :
      (await cache.read({ type: 'PREPARED_RASTER', artifactId: prepared }, signal)).PREPARED_RASTER
    if (!base.raster || !sameGrid(grid, base.raster)) return
    const original = originalId(job, prepared, definition)
    const candidates = new Map<string, { label: string, type: string }>()
    if (original) candidates.set(original, { label: 'Original', type: 'SOURCE_RASTER' })
    if (prepared !== item.artifactId && base.previewUrl) {
      candidates.set(prepared, { label: 'Prepared image', type: 'PREPARED_RASTER' })
    }
    for (const stage of job.stages) {
      for (const output of Object.values(stage.outputs)) {
        if (output.artifactId !== item.artifactId && output.type === 'DERIVED_RASTER'
            && preparedId(job, output, definition) === prepared) {
          candidates.set(output.artifactId, { label: stage.stageId, type: output.type })
        }
      }
    }
    const layers = await Promise.all([...candidates].map(async ([artifactId, { label, type }]) => {
      try {
        const other = (await cache.read({ type, artifactId }, signal))[type]
        if (other.previewUrl && other.raster && sameGrid(grid, other.raster)) {
          const isMultiband = type !== 'DERIVED_RASTER' && (other.raster.bandNames?.length ?? 0) >= 2
          return {
            label: type === 'SOURCE_RASTER' || type === 'PREPARED_RASTER'
              ? label
              : [other.raster.bandNames?.[0], label].filter(Boolean).join(' '),
            url: other.previewUrl,
            bandNames: other.raster.bandNames,
            isMultiband,
          }
        }
      } catch {
        signal.throwIfAborted()
      }
    }))
    return { source: prepared, layers: layers.filter(layer => layer !== undefined) }
  }, [prepared, definition, item, job, cache])
  const { result, retry } = useResource(read)
  const data = result.status === 'ready' ? result.data : undefined
  const producer = job.stages.find(stage => Object.values(stage.outputs).some(output => output.artifactId === item.artifactId))
  const port = producer && Object.keys(producer.outputs).find(key => producer.outputs[key].artifactId === item.artifactId)
  return (
    <div className="layer-slot">
      {result.status === 'error' && (
        <p role="alert" className="status-banner error">
          {result.message}{' '}
          <button type="button" className="outline" onClick={retry}>Retry layers</button>
        </p>
      )}
      <RasterMap project={project} label={rasterLabel(item, name)} origin={{ stageId: producer?.stageId, port, name }}
        numericUrl={geoTiffUrl(project, job, item)}
        item={item} locating={loading || result.status === 'loading'} layers={data?.layers}
        source={item.type === 'PREPARED_RASTER' ? prepared : data?.source} />
    </div>
  )
}

function Layers({ project, job, layers }: { project: string, job: Job, layers: [string, Metadata][] }) {
  const read = useCallback((signal: AbortSignal) => load(job.pipelineId, job.revision, signal),
    [job.pipelineId, job.revision])
  const { result, retry } = useResource(read)
  return (
    <>
      {result.status === 'error' && (
        <p role="alert" className="status-banner error">
          {result.message}{' '}
          <button type="button" className="outline" onClick={retry}>Retry source lookup</button>
        </p>
      )}
      <div className={`layers${layers.length > 1 ? ' multi' : ''}`}>
        {layers.map(([name, item]) => (
          <ResultLayer key={name + item.artifactId} project={project} name={name} item={item} job={job}
            loading={result.status === 'loading'} definition={result.status === 'ready' ? result.data : undefined} />
        ))}
      </div>
    </>
  )
}

function ResultContent({ project, job, output, name }: { project: string, job: Job, output: Output, name: string }) {
  const resource = useExpansion(output)
  return (
    <Resource label="result" {...resource}>
      {data => {
        const entries = Object.entries(data)
        const layers: [string, Metadata][] = entries.filter(([, item]) => item.raster)
          .map(([key, item]) => [output.type === 'RESULT_BUNDLE' ? key : name, item])
        return (
          <>
            {layers.length > 0 && (
              <Suspense fallback={<p className="route-loading" role="status">Loading map…</p>}>
                <Layers project={project} job={job} layers={layers} />
              </Suspense>
            )}
            {entries.map(([key, item]) => item.profileUrl && (
              <StoredProfile key={key} url={item.profileUrl} />
            ))}
          </>
        )
      }}
    </Resource>
  )
}

type ResultsProps = { job: Job, project: string, checked?: RunDetail, extraActions?: React.ReactNode }

// Failed runs and successful non-raster outputs still need artifact inspection.
function ArtifactResults({ job, project, extraActions, checked }: ResultsProps) {
  const [index, setIndex] = useState(0)
  const entries = resultList(job)
  const safeIndex = Math.min(index, Math.max(0, entries.length - 1))
  const selected = entries[safeIndex]
  if (!selected) {
    return (
      <p className="route-loading">
        {job.state === 'FAILED' ? 'Failed run. No diagnostic outputs available.' : 'No results available for this job.'}
      </p>
    )
  }
  return (
    <section className="results-shell" aria-label="Result inspection">
      <div className="results-bar">
        <div className="results-meta">
          <h2>{job.state === 'FAILED' ? 'Diagnostic outputs' : 'Results'}</h2>
          <RunTitle job={job} project={project} checked={checked} />
        </div>
        <div className="results-controls">
          <label className="result-select-label">
            <span className="sr-only">{job.state === 'FAILED' ? 'Diagnostic artifact' : 'Result'}</span>
            <select name="resultLayer" value={safeIndex} onChange={event => setIndex(Number(event.target.value))}>
              {entries.map(({ name, output }, i) => output.type === 'DERIVED_RASTER'
                ? <DerivedOption key={name} output={output} index={i} />
                : <option key={name} value={i}>
                  {output.type === 'PREPARED_RASTER' && name === 'image-preview'
                    ? 'Prepared image' : `${name} (${output.type})`}
                </option>)}
            </select>
          </label>
          {extraActions}
        </div>
      </div>

      <ResultContent key={[project, job.jobId, selected.output.artifactId, selected.name].join('/')}
        project={project} job={job} {...selected} />

    </section>
  )
}


function ResultBundle({ output, names, layers, select, profiles }: {
  output: Output, names: string[], layers: RunLayer[], select: (id: string) => void, profiles: Map<string, Output>
}) {
  const resource = useExpansion(output)
  return (
    <section className="result-bundle" aria-label={`Result bundle ${names.join(', ')}`}>
      <div>
        <h3>Result bundle · {names.join(', ')}</h3>
        <code>{output.artifactId}</code>
      </div>
      <Resource label="result bundle" {...resource}>
        {children => {
          const shortcuts = ['ndvi', 'ndwi'].map(port => bundleShortcut(port, children[port], layers))
          const warnings = shortcuts.filter(link => link.warning)
          return <>
            <div className="results-controls">
              {shortcuts.map(({ port, id, label, warning }) => (
                <button key={port} type="button" className="outline" disabled={!id}
                  aria-describedby={warning ? output.artifactId + '-' + port : undefined}
                  onClick={() => id && select(id)}>{label}</button>
              ))}
              <button type="button" className="outline" disabled={!profiles.has(children.profile.artifactId)}
                onClick={() => document.getElementById('profile-' + children.profile.artifactId)?.focus()}>
                Spectral profile
              </button>
            </div>
            {!!warnings.length && <div className="status-banner warn" role="status">
              {warnings.map(({ port, warning }) =>
                <div key={port} id={output.artifactId + '-' + port}>{warning}</div>)}
            </div>}
          </>
        }}
      </Resource>
    </section>
  )
}

function Gallery({ layers, project, job }: { layers: RunLayer[], project: string, job: Job }) {
  const [id, choose] = useState(() => {
    const index = layers.find(layer => layer.item.type === 'DERIVED_RASTER' && layer.item.raster?.srid !== 4326)
    return (index ?? layers[0]).item.artifactId
  })
  const [failed, markFailed] = useState(false)
  const bundles = resultBundles(job.results)
  const profiles = new Map(job.stages.flatMap(stage => Object.values(stage.outputs))
    .filter(output => output.type === 'SPECTRAL_PROFILE').map(output => [output.artifactId, output]))
  const fallback = layers.find(layer => layer.item.type !== 'SOURCE_RASTER')
  const active = layers.find(layer => layer.item.artifactId === id) ?? layers[0]
  const group = layers.filter(layer => layer === active || active.source && active.source === layer.source
    || active.area && active.area === layer.area)
  return <>
    {(failed || !layers.some(layer => layer.item.type === 'SOURCE_RASTER')) && <p>Original preview unavailable.</p>}
    <Suspense fallback={<p role="status">Loading map…</p>}>
      <RasterMap key={active.area ?? active.source ?? id} item={active.item} label={active.label}
        numericUrl={geoTiffUrl(project, job, active.item)}
        renderLayerLinks={bundles.length ? select => bundles.map(bundle => (
          <ResultBundle key={bundle.output.artifactId} {...bundle} layers={layers} select={select} profiles={profiles} />
        )) : undefined}
        failedOriginal={fallback ? () => {
          markFailed(true)
          choose(fallback.item.artifactId)
        } : undefined}
        project={project} source={active.source} group={group} choices={layers} choose={next => {
          if (next === layers[0].item.artifactId) markFailed(false)
          choose(next)
        }} />
    </Suspense>
    {[...profiles].map(([id, output]) => (
      <section key={id} id={'profile-' + id} tabIndex={-1} aria-label="Saved spectral profile">
        <ResultContent project={project} job={job} name="profile" output={output} />
      </section>
    ))}
  </>
}

function RunResults(props: ResultsProps) {
  const { job, project, extraActions, checked } = props
  const read = useCallback(async (signal: AbortSignal) => {
    const [graph, detail] = await Promise.all([
      load(job.pipelineId, job.revision, signal), checked ?? runDetail(project, job.jobId, signal),
    ])
    if (detail.revision !== job.revision) throw new Error('Run version mismatch.')
    const result = await runLayers(job, graph, signal, detail.outputLabels, detail.inputIds)
    const pair = result.layers.find(layer => layer.pair)?.pair
    const title = pair ? graph.name + ' · ' + pair.start + ' → ' + pair.end :
      [graph.name, ...new Set(Object.values(detail.inputNames))].join(' · ')
    return { ...result, title }
  }, [job, project, checked])
  const resource = useResource(read)
  return <Resource label="run layers" {...resource}>{({layers, errors, title}) => layers.length ?
    <section className="results-shell" aria-label="Result inspection">
      <div className="results-bar"><div className="results-meta"><h2>Results</h2>
        <small className="run-subtitle">{title} · v{job.revision} · {job.jobId.slice(0,8)}</small></div>
        <div className="results-controls">{extraActions}</div></div>
      {errors.length > 0 && <p role="alert">Unavailable layers: {errors.join(', ')} <button onClick={resource.retry}>Retry</button></p>}
      <Gallery layers={layers} project={project} job={job} />
    </section> : <ArtifactResults {...props} />}</Resource>
}

export function Results(props: ResultsProps) {
  const cache = useMemo(() => createExpansionCache(), [props.project, props.job.jobId])
  useEffect(() => cache.clear, [cache])
  return <ExpansionContext.Provider value={cache}>
    {props.job.state === 'SUCCEEDED' && Object.keys(props.job.results).length
      ? <RunResults key={props.job.jobId} {...props} /> : <ArtifactResults {...props} />}
  </ExpansionContext.Provider>
}
