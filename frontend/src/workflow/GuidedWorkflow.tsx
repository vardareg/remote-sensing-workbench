import { useEffect, useSyncExternalStore } from 'react'
import { DatePair } from './DatePair'
import { areaAnalysis, isRegion } from './region'
import { RegionPicker } from './RegionPicker'
import type { Source } from './useSources'
import { BandDisplayControls, ColorPresets } from '../library/BandDisplayControls'
import {
  bandDisplayKeys,
  displayCaption,
  getBandDisplayVersion,
  hasSavedBandDisplay,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
  subscribeBandDisplay,
  type BandDisplayState,
} from '../library/bandDisplay'
import { Thumbnail } from '../library/Library'
import { libraryLink } from '../workspace/navigation'
import { areaKey } from './operations'
import { OperationPicker } from './AnalysisPicker'
import { analysisState, reconnect, toggleIndex, type Guided } from './guided'
import type { StageNode, Wire } from './graph'
import './guided.css'

export function GuidedWorkflow({ projectId, model, source, later, choose, replace, runAction }: {
  projectId?: string
  model: Guided
  source: Source
  later?: Source
  choose: (role?: 'before' | 'after') => void
  replace: (nodes: StageNode[], wires: Wire[]) => void
  runAction?: { run: () => void, disabled: boolean, busy?: boolean }
}) {
  const { image, loading, error, retry } = source
  const { selected, available, outputs } = analysisState(model, image?.raster || image?.product ? image : undefined)
  const apply = ({ nodes, wires }: Pick<Guided, 'nodes' | 'wires'>) => replace(nodes, wires)
  const report = model.branches[areaKey]?.node
  const threshold = report?.data.parameters.threshold
  const keys = selected.map(key => model.branches[key].choice.key)
  const inputs = Object.fromEntries(Object.values(model.branches).map(b => {
    const wire = model.wires.find(w => w.target === b.node.id)
    return [b.choice.key, Object.values(model.branches).find(p => p.node.id === wire?.source)?.choice.key ?? '']
  }))
  const product = image?.product
  const areaAnalyses = product ? selected.filter(key => available.includes(key)).flatMap(key => {
    const { choice } = model.branches[key]
    const gridKey = key === areaKey ? outputs.includes(key) && inputs[choice.key] : choice.key
    return gridKey ? [areaAnalysis(product, choice, gridKey, !!later)] : []
  }) : undefined
  const resolutions = [...new Set(areaAnalyses?.map(analysis => analysis.metres))].sort((a, b) => a - b)
  const required = new Set(outputs.flatMap(key => model.branches[key].choice.requiredBands))
  const swir = required.has('SWIR1') || required.has('SWIR2')
  const visible = !swir || required.has('red') || required.has('green')
  const landsat = image?.product?.version === 2
  const bands = landsat ? [
    ...(!swir || required.has('red') ? ['SR_B4 · red'] : []), 'SR_B5 · NIR',
    ...(required.has('green') ? ['SR_B3 · green'] : []),
    ...(required.has('SWIR1') ? ['SR_B6 · SWIR1'] : []), ...(required.has('SWIR2') ? ['SR_B7 · SWIR2'] : []),
  ] : image?.product ? [
    ...(visible ? ['B04 · red', 'B08 · NIR'] : []), ...(required.has('green') ? ['B03 · green'] : []),
    ...(swir ? ['B8A · narrow NIR'] : []), ...(required.has('SWIR1') ? ['B11 · SWIR1'] : []),
    ...(required.has('SWIR2') ? ['B12 · SWIR2'] : []),
  ] : image?.raster?.bandNames ?? []
  const displayVersionRead = useSyncExternalStore(subscribeBandDisplay, getBandDisplayVersion, getBandDisplayVersion)
  void displayVersionRead
  const display = image?.raster
    ? readBandDisplay(
      bandDisplayKeys({ projectId, itemId: image.item.itemId, uploadId: image.item.uploadId }),
      bands,
    )
    : undefined

  // Seed project-level display once so Results inherits the same band choice even for older projects.
  useEffect(() => {
    if (!projectId || !image?.raster || !display) return
    const projectKey = `project:${projectId}`
    if (!hasSavedBandDisplay(projectKey)) {
      saveBandDisplay([projectKey], display)
    }
  }, [projectId, image, display])

  function updateDisplay(next: BandDisplayState) {
    if (!image?.raster) return
    saveBandDisplay(
      bandDisplayKeys({ projectId, itemId: image.item.itemId, uploadId: image.item.uploadId }),
      next,
    )
  }

  const spec = image?.raster && display ? previewSpec(display, bands) : undefined
  const caption = image?.raster && display ? displayCaption(display, bands) : 'First band preview'
  return (
    <div className="guided-pane">
      <section className="guided-stage" aria-label="Source image">
        <h2 className="step-heading"><span>1</span>{later ? 'Source dates' : 'Source'}</h2>
        {loading && <p role="status" className="guided-status">Checking image bands…</p>}
        {error && (
          <p role="alert" className="guided-error">
            {error}{' '}
            <button type="button" className="outline" onClick={retry}>Retry image</button>
          </p>
        )}
        {image?.product && isRegion(model.ingest.data.parameters)
          ? <RegionPicker key={image.item.itemId} item={image.item} product={image.product} area={model.ingest.data.parameters}
              interactive later={later?.image} analyses={keys} paired={!!later} summaryAnalyses={areaAnalyses}
              change={parameters => replace(model.nodes.map(node => node === model.ingest || node === model.coarse?.ingest
                ? { ...node, data: { ...node.data, parameters } } : node), model.wires)} />
          : image?.raster ? (
          <div className="guided-frame">
            <div className="guided-frame-top">
              <span className="preview-label">Preview</span>
              <span className="mono">{image.item.displayName}</span>
              <span className="stage-badge">{caption}</span>
            </div>
            <div className="guided-image-box" style={{ aspectRatio: `${image.raster.width} / ${image.raster.height}` }}>
              <Thumbnail key={image.item.itemId}
                item={image.item} spec={spec} eager
                width={image.raster.width} height={image.raster.height} />
            </div>
            <div className="guided-caption">
              <span className="mono">{image.raster.width} × {image.raster.height} px, {bands.join(', ')}</span>
              <a href={libraryLink(image.item.itemId)}>Inspect in library</a>
            </div>
          </div>
        ) : !loading && !error && (
          <div className="guided-empty">
            <h2>No source image selected</h2>
            <button type="button" className="primary" onClick={() => choose()}>Choose image</button>
          </div>
        )}
        {model.missingSource && !selected.length && (
          <button type="button" className="outline" onClick={() => apply(reconnect(model))}>
            Connect source image
          </button>
        )}
        <div className="guided-dock-top">
          {display && <ColorPresets bands={bands} value={display} onChange={updateDisplay} />}
          <button type="button" className="text-action" onClick={() => choose()}>
            {later ? 'Replace earlier image' : image ? 'Change image' : 'Choose image'}
          </button>
          {later && <button type="button" className="text-action" onClick={() => choose('after')}>Replace later image</button>}
        </div>

      </section>
      <section className="prepare-step">
        <h2 className="step-heading"><span>2</span>Prepare image</h2>
        <div>
          {later && <DatePair first={image} second={later.image} longDate showGridNote={false} />}
          {later?.error && <p role="alert">{later.error} <button onClick={later.retry}>Retry</button></p>}
          {later && <div className="prepare-description">
            <strong>Area compared</strong>
            <p>Only the area covered by both images is compared. Both dates are aligned to the earlier image’s grid.</p>
          </div>}
          {product ? <>
            <div className="prepare-description">
              <strong>Analysis resolution</strong>
              {resolutions.length ? <dl className="prepare-resolutions">
                {resolutions.map(metres => <div key={metres}>
                  <dt>{metres} m</dt>
                  <dd>{areaAnalyses?.filter(analysis => analysis.metres === metres).map(analysis => analysis.label).join(', ')}</dd>
                </div>)}
              </dl> : <p>Select an available analysis to see its resolution.</p>}
            </div>
            <div className="prepare-description">
              <strong>Pixels used</strong>
              <p>{landsat
                ? 'Water is included. Missing data, clouds and their edges, cirrus, cloud shadows, snow, terrain-obscured pixels and saturated band values are excluded.'
                : 'Vegetation, bare ground and water are included. Other classes, including clouds, cloud shadows and snow, are excluded, along with missing data.'}</p>
            </div>
          </> : <p>{model.missingSource ? 'Connect the source image.' : bands.length
            ? 'The image is prepared once for all selected analyses.' : 'Waiting for image bands.'}</p>}
          {!!bands.length && <details className="prepare-details">
            <summary>Processing details</summary>
            <p><strong>Bands</strong> · {bands.join(' · ')}</p>
            {product && <>
              <p>Valid samples are converted to surface reflectance using the product’s scale and band offsets.</p>
              <p>{landsat
                ? 'The 30 m QA_PIXEL and QA_RADSAT bands flag invalid pixels and saturation in each band used by an analysis.'
                : 'The 20 m Scene Classification Layer (SCL) keeps classes 4, 5 and 6. For 10 m analysis, each pixel uses the nearest 20 m classification.'}</p>
            </>}
          </details>}
        </div>
      </section>
      <aside className="guided-dock" aria-label="Analyses">
        <h2 className="step-heading"><span>3</span>Select analyses</h2>
        <OperationPicker image={image} paired={!!later} catalogue={model.catalogue}
          selected={keys}
          threshold={typeof threshold === 'number' ? threshold : undefined}
          changeThreshold={value => replace(model.nodes.map(node => node === report
            ? { ...node, data: { ...node.data, parameters: value === undefined ? {} : { threshold: value } } }
            : node), model.wires)}
          toggle={key => apply(toggleIndex(model, key))}
          inputs={inputs}
          connect={(key,parent) => apply(reconnect(model, selected.find(k => model.branches[k].choice.key === key), parent))} />
        {model.missingSource && !!selected.length && <button onClick={() => apply(reconnect(model))}>Connect source image</button>}
        {selected.map(key => model.branches[key].missing && model.branches[key].choice.input === 'PREPARED_RASTER' &&
          <button key={key} onClick={() => apply(reconnect(model,key))}>Connect prepared image</button>)}

        {!!available.length && selected.some(op => !available.includes(op)) && (
          <p role="alert">Deselect the unavailable analysis or change the image.</p>
        )}

        {image?.raster && display && (
          <details className="preview-options">
            <summary>Preview settings</summary>
            <BandDisplayControls hidePresets bands={bands} value={display} onChange={updateDisplay} />
          </details>
        )}

        <div className="guided-dock-footer" aria-live="polite">
          <p className="expected-summary">
            {!selected.length
              ? 'Select at least one analysis to run.'
              : later ? <><strong>{outputs.filter(key => key !== areaKey).length * 3} analysis layers</strong> · Before, after and change. dNBR uses before minus after. Other changes use after minus before.</>
              : outputs.length > 0
                ? <>Expected outputs: <strong>{outputs.map(op => op === areaKey ? 'Threshold area' : model.branches[op].choice.operationId).join(', ')}</strong>. Select a pixel in Results after the run.</>
                : 'No compatible maps ready.'}
          </p>
          {runAction && (
            <button type="button" className="primary guided-run"
              disabled={runAction.disabled} onClick={runAction.run}>
              {runAction.busy ? 'Starting…' : 'Run analysis'}
            </button>
          )}
        </div>
      </aside>
    </div>
  )
}
