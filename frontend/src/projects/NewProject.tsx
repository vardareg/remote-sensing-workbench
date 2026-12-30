import { commonOperations } from '../workflow/dates'
import { DatePair } from '../workflow/DatePair'
import { productReader } from '../api/products'
import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { indices, getImage, pairIssue, type Detail } from '../api/library'
import { getCatalogue } from '../api/platform'
import { createProject, type CreateProject } from '../api/projects'
import { BandDisplayControls, ColorPresets } from '../library/BandDisplayControls'
import {
  bandDisplayKeys,
  displayCaption,
  normalizeBandDisplay,
  previewSpec,
  readBandDisplay,
  saveBandDisplay,
  type BandDisplayState,
} from '../library/bandDisplay'
import ImagePicker from '../library/ImagePicker'
import { Thumbnail } from '../library/Library'
import { Resource, useResource } from '../Resource'
import { RegionPicker } from '../workflow/RegionPicker'
import { areaAnalysis, areaSelection, fullTile, square, type Region } from '../workflow/region'
import { OperationPicker } from '../workflow/AnalysisPicker'
import { areaKey, operations, reason, selections } from '../workflow/operations'
import { TopMasthead } from '../workspace/WorkspaceShell'
import { libraryLink, newProjectLink, projectLink } from '../workspace/navigation'

type Setup = { laterId?: string, threshold?: number, name: string, region?: Region, itemId?: string, advanced?: boolean, inputs?: Record<string,string>, analyses?: string[], pending?: CreateProject }

function saveSetup(setup?: Setup) {
  const state = { ...history.state }
  if (setup) state.projectSetup = setup
  else delete state.projectSetup
  history.replaceState(state, '', setup ? location.href : newProjectLink())
}

export default function NewProject({ initialItemId }: { initialItemId?: string }) {
  const catalogue = useResource(getCatalogue)
  const data = catalogue.result.status === 'ready' ? catalogue.result.data : undefined
  const [entryHash] = useState(() => location.hash)
  const [saved] = useState<Setup | undefined>(() => history.state?.projectSetup)
  const [itemId, setItemId] = useState(saved ? saved.itemId : initialItemId)
  const [loading, setLoading] = useState(!!itemId)
  const [name, setName] = useState(saved?.name ?? '')
  const [region, setRegion] = useState<Region | undefined>(saved?.region)
  const [image, setImage] = useState<Detail>()
  const [later, setLater] = useState<Detail>()
  const [picking, setPicking] = useState(false)
  const picker = useRef<HTMLDialogElement>(null)
  const [display, setDisplay] = useState<BandDisplayState>()
  const [analyses, setAnalyses] = useState<string[]>(saved?.analyses ?? [])
  const [advanced, setAdvanced] = useState(saved?.advanced ?? false)
  const [threshold, setThreshold] = useState(saved?.threshold)
  const [inputs, setInputs] = useState(saved?.inputs ?? {})
  const [changing, setChanging] = useState(false)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const pending = useRef(saved?.pending)
  const active = useRef<AbortController | null>(null)
  useEffect(() => () => active.current?.abort(), [])

  useLayoutEffect(() => {
    if (location.hash === entryHash) {
      saveSetup({ name, itemId, laterId: loading ? saved?.laterId : later?.item.itemId, region, advanced, inputs, threshold, analyses: loading ? saved?.analyses : analyses, pending: pending.current })
    }
  }, [name, itemId, later, region, advanced, inputs, threshold, analyses, loading, saved, entryHash])

  function updateDisplay(next: BandDisplayState) {
    setDisplay(next)
    if (image) {
      saveBandDisplay(bandDisplayKeys({ itemId: image.item.itemId, uploadId: image.item.uploadId }), next)
    }
  }

  useEffect(() => {
    if (!loading || !itemId) return
    const controller = new AbortController()
    Promise.all([getImage(itemId, controller.signal), saved?.laterId ? getImage(saved.laterId, controller.signal) : undefined])
      .then(([detail, second]) => {
        if (controller.signal.aborted) return
        setLater(second)
        if (!detail.raster && !detail.product) throw new Error('Image unavailable.')
        setLoading(false)
        setImage(detail)
        const keys = bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId })
        if (detail.raster) setDisplay(readBandDisplay(keys, detail.raster.bandNames))
        if (detail.product) setRegion(saved?.region ?? square(detail.product.grids[0]))
        if (!saved) setName(current => current || detail.item.displayName.replace(/\.(tiff?|zip|tar)$/i, '').slice(0, 120))
        setAnalyses(saved?.analyses ?? indices(detail).slice(0, 1).map(op => 'band-math/' + op))
      }).catch(() => {
        if (controller.signal.aborted) return
        setLoading(false)
        setItemId(undefined)
        setAnalyses([])
        setError('Could not load the saved image. Choose another image or upload it again.')
      })
    return () => controller.abort()
  }, [itemId, loading, saved])

  const chosen = data && !advanced ? selections(data, analyses.toSorted(), inputs, threshold) : []
  const unavailable = image?.product && data?.unavailableReaders?.[productReader(image.product)]
  const eligible = commonOperations(image, later)
  const thresholdSource = chosen.find(op => op.pluginId + '/' + op.operationId === areaKey)?.inputOperation
  const areaAnalyses = !advanced && data && eligible && image?.product
    ? operations(data).filter(op => op.basic && analyses.includes(op.key) && !reason(eligible, op))
      .flatMap(op => {
        const gridKey = op.key === areaKey ? thresholdSource : op.key
        return gridKey ? [areaAnalysis(image.product!, op, gridKey, !!later)] : []
      })
    : []
  const issue = later && pairIssue(image, later)
  const canCreate = data && image && eligible && !issue && (image.raster || image.product && region && !unavailable
    && !areaSelection(image.product, advanced ? [] : analyses, region, later?.product).error) && name.trim() && (advanced || analyses.length > 0
    && chosen.length === analyses.length && analyses.every(key =>
      operations(data).some(op => op.key === key && !reason(eligible,op))))

  async function create() {
    if (!image || !canCreate || active.current) return
    const command = { displayName: name.trim(), itemId: later ? undefined : image.item.itemId,
      inputs: later ? [{ role: 'before' as const, itemId: image.item.itemId }, { role: 'after' as const, itemId: later.item.itemId }] : undefined,
      region: image.product ? region : undefined, workflowMode: advanced ? 'ADVANCED' as const : 'BASIC' as const, selections: chosen }
    const previous = pending.current
    if (!previous || previous.displayName !== command.displayName || previous.itemId !== command.itemId
      || JSON.stringify(previous.inputs) !== JSON.stringify(command.inputs)
      || JSON.stringify(previous.region) !== JSON.stringify(command.region)
      || previous.workflowMode !== command.workflowMode || JSON.stringify(previous.selections) !== JSON.stringify(chosen)) {
      pending.current = { ...command, clientRequestId: crypto.randomUUID() }
    }
    saveSetup({ name, itemId, laterId: loading ? saved?.laterId : later?.item.itemId, region, advanced, inputs, threshold, analyses, pending: pending.current })
    const controller = new AbortController()
    active.current = controller
    setBusy(true)
    setError('')
    try {
      const { project } = await createProject(pending.current!, controller.signal)
      if (!controller.signal.aborted) {
        if (display) {
          saveBandDisplay(
            bandDisplayKeys({ projectId: project.projectId, itemId: image.item.itemId, uploadId: image.item.uploadId }),
            display,
          )
        }
        if (location.hash !== entryHash) return
        saveSetup()
        location.replace(projectLink(project.projectId))
      }
    } catch (cause) {
      if (!controller.signal.aborted) setError(cause instanceof Error ? cause.message : 'Could not create project.')
    } finally {
      active.current = null
      setBusy(false)
    }
  }

  const spec = image?.raster && display ? previewSpec(display, image.raster.bandNames) : undefined

  return (
    <>
    <TopMasthead active="new" cancel={() => saveSetup()} />
    <div className="setup-pane">
      <h1>New project</h1>
      <section className={`setup-stage${image?.raster || image?.product ? '' : ' empty-stage'}`} aria-label="Source image">
        {image?.product && region ? <>
          <RegionPicker key={image.item.itemId} interactive later={later} item={image.item} product={image.product} area={region} paired={!!later}
            analyses={advanced ? [] : analyses} summaryAnalyses={areaAnalyses} change={setRegion} disabled={busy} />
          <div className="setup-stage-meta">
            <a href={libraryLink(image.item.itemId)}>Inspect in library</a>
            <button type="button" disabled={busy} onClick={() => {
              setItemId(undefined); setImage(undefined); setLater(undefined); setRegion(undefined); setChanging(true); setError('')
            }}>Change image</button>
          </div>
        </> : image?.raster ? (
          <div className="setup-stage-frame">
            <div className="library-stage-top" style={{ width: '100%' }}>
              <span className="preview-label">Preview</span>
              <span className="mono">{image.item.displayName}</span>
              <span className="stage-badge">{display ? displayCaption(display, image.raster.bandNames) : 'First band preview'}</span>
            </div>
            <Thumbnail key={image.item.itemId}
              item={image.item} spec={spec} eager
              width={image.raster.width} height={image.raster.height} />
            <div className="setup-stage-meta">
              {display && <ColorPresets bands={image.raster.bandNames} value={display} onChange={updateDisplay} />}
              <span className="mono">{image.raster.width} × {image.raster.height} px, {image.raster.bandNames.join(', ')}</span>
              <div style={{ display: 'flex', gap: '12px' }}>
                <a href={libraryLink(image.item.itemId)}>Inspect in library</a>
                <button type="button" disabled={busy}
                  onClick={() => { setItemId(undefined); setImage(undefined); setDisplay(undefined); setChanging(true); setError('') }}>
                  Change image
                </button>
              </div>
            </div>
          </div>
        ) : (
          <div className="setup-source-picker">
            <p style={{ marginBottom: '16px' }}>Choose imagery from Data Library or upload a file from your computer.</p>
            {loading ? <p role="status">Loading image…</p> : <ImagePicker projectSetup onConfirm={(_, detail, chosenDisplay) => {
              setError('')
              setItemId(detail.item.itemId)
              setImage(detail)
              setRegion(detail.product ? square(detail.product.grids[0]) : undefined)
              if (detail.raster) {
                const keys = bandDisplayKeys({ itemId: detail.item.itemId, uploadId: detail.item.uploadId })
                const nextDisplay = chosenDisplay
                  ? normalizeBandDisplay(chosenDisplay, detail.raster.bandNames)
                  : readBandDisplay(keys, detail.raster.bandNames)
                saveBandDisplay(keys, nextDisplay)
                setDisplay(nextDisplay)
              } else {
                setDisplay(undefined)
              }
              setName(current => current || detail.item.displayName.replace(/\.(tiff?|zip|tar)$/i, '').slice(0, 120))
              if (!changing) setAnalyses(indices(detail).slice(0,1).map(op => 'band-math/' + op))
            }} />}
          </div>
        )}
      </section>

      <form className="setup-form" onSubmit={event => { event.preventDefault(); void create() }}>
        <label className="field-label">
          Project name
          <input name="displayName" autoComplete="off" className="text-field" required maxLength={120}
            disabled={busy} value={name} placeholder="İzmir coastal survey…"
            onChange={event => setName(event.target.value)} />
        </label>

        {image?.product && <section className="inspector-section change-setup">
          <h2>Acquisition dates</h2>
          {later ? <DatePair first={image} second={later} /> :
            <p>Single date · {image.product.acquiredAt.slice(0, 10)}</p>}
          <div className="date-actions">
            <button type="button" className="outline" disabled={busy} onClick={() => {
              setPicking(true)
              picker.current?.showModal()
            }}>{later ? 'Replace second date' : 'Add second date'}</button>
            {later && <button type="button" disabled={busy} onClick={() => setLater(undefined)}>Use one date</button>}
          </div>
          {issue && <p role="alert">{issue}</p>}
          <dialog ref={picker} aria-label="Choose second date" onClose={() => setPicking(false)}>
            <div className="dialog-heading">
              <h2>Choose another acquisition</h2>
              <button type="button" onClick={() => picker.current?.close()}>Cancel</button>
            </div>
            {picking && <ImagePicker projectSetup firstDate={image} accept="UPLOADED_PRODUCT" reader={productReader(image.product)}
              onConfirm={(_, other) => {
                if (!image.product || !other.product) return
                if (other.product.acquiredAt < image.product.acquiredAt) {
                  setLater(image)
                  setItemId(other.item.itemId)
                  setImage(other)
                  // Only an explicit Full scene follows the new reference tile.
                  // Keep even an invalid rectangle or polygon available for correction.
                  if (region?.fullScene) setRegion(fullTile(other.product.grids[0]))
                } else setLater(other)
                picker.current?.close()
              }} />}
          </dialog>
        </section>}

        {image?.raster && display && (
          <details className="inspector-section">
            <summary>Preview settings</summary>
            <BandDisplayControls hidePresets bands={image.raster.bandNames} value={display} onChange={updateDisplay} />
          </details>
        )}

        <div className="inspector-section">
          <h2>Workflow mode</h2>
          <div className="mode-switch" role="group" aria-label="Workflow mode">
            <button type="button" disabled={busy} aria-pressed={!advanced} onClick={() => setAdvanced(false)}>Basic</button>
            <button type="button" disabled={busy} aria-pressed={advanced} onClick={() => setAdvanced(true)}>Advanced</button>
          </div>
          <Resource label="analysis catalogue" {...catalogue}>
            {catalogueData => advanced ? <p>{later ? 'Two sources and preparations. Connect your indices to Index change.' : 'Source → Prepare image. Add analyses in the editor.'}</p> :
              <OperationPicker catalogue={catalogueData} image={eligible} paired={!!later} disabled={busy} selected={analyses}
                toggle={key => setAnalyses(analyses.includes(key) ? analyses.filter(a => a !== key) : [...analyses, key])}
                threshold={threshold} changeThreshold={setThreshold}
                inputs={inputs} connect={(key,parent) => setInputs({...inputs,[key]: parent})} />}
          </Resource>
          <button type="button" onClick={() => {
            catalogue.retry()
            if (itemId) {
              const id = itemId
              getImage(id).then(next => setImage(current => current?.item.itemId === id ? next : current))
                .catch(() => setError('Could not refresh image compatibility.'))
            }
          }}>Refresh catalogue</button>
        </div>

        {unavailable && <p role="alert">Satellite processing unavailable. {unavailable}</p>}
        {error && <p role="alert">{error}</p>}

        <div className="setup-actions">
          <button type="submit" className="primary" disabled={busy || !canCreate}>
            {busy ? 'Creating…' : advanced ? 'Create & open editor' : 'Create project'}
          </button>
        </div>
      </form>
    </div>
    </>
  )
}
