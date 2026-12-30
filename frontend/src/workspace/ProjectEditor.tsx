import { pairIssue, registerImage } from '../api/library'
import { type Ref, useCallback, useContext, useImperativeHandle, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { Activity } from '../activity/Activity'
import { draftPath, getDraft, type Draft, type InputBinding } from '../api/drafts'
import { load, type Definition } from '../api/pipelines'
import { getCatalogue, type Catalogue } from '../api/platform'
import { getProject, type ProjectSummary } from '../api/projects'
import { ProjectMonitor } from '../jobs/JobMonitor'
import { AdvancedArea } from '../workflow/AdvancedArea'
import { areaSelection, isRegion } from '../workflow/region'
import { readerAreas } from '../workflow/validation'
import { useSources } from '../workflow/useSources'
import { compatible, ProjectRunForm } from '../jobs/RunForm'
import { bandDisplayKeys, normalizeBandDisplay, saveBandDisplay } from '../library/bandDisplay'
import ImagePicker from '../library/ImagePicker'
import { Resource, useResource } from '../Resource'
import { duplicateStage, graph, templates, type StageNode, type Wire } from '../workflow/graph'
import { draftLabels, outputLabel } from '../workflow/outputLabels'
import { analysisState, guidedGraph } from '../workflow/guided'
import { commonOperations, datedGraph, expandDates } from '../workflow/dates'
import { GuidedWorkflow } from '../workflow/GuidedWorkflow'
import { restore } from '../workflow/revision'
import { StageList } from '../workflow/StageList'
import type { WorkflowGraph } from '../workflow/useWorkflowGraph'
import { Workflow } from '../workflow/Workflow'
import { NavigationGuard, projectLink, type ProjectRoute } from './navigation'
import { ProjectHeader } from './ProjectHeader'
import { draftSnapshot, useDraft } from './useDraft'
import { useGraphHistory } from './useGraphHistory'
import { useProjectRuns } from './useProjectRuns'

function counts(stages: number, connections: number, outputs: number) {
  return [[stages, 'stage'], [connections, 'connection'], [outputs, 'output']]
    .map(([n, name]) => n + ' ' + name + (n === 1 ? '' : 's')).join(' · ')
}

type Runs = ReturnType<typeof useProjectRuns>
type EditorActions = { restore: (revision: number) => Promise<void>, focus: (stage: string) => string | undefined }

function Controls({ projectId, initial, inputs, setInputs, state, runs, guided, setGuided, actions, setBase, clearNotice }: {
  clearNotice: () => void
  projectId: string
  actions: Ref<EditorActions>
  setBase: (value: Definition) => void
  guided: boolean
  setGuided: (value: boolean) => void
  initial: Draft
  inputs: InputBinding[]
  setInputs: React.Dispatch<React.SetStateAction<InputBinding[]>>
  state: WorkflowGraph
  runs: Runs
}) {
  const { nodes, wires, pipeline, catalogue, setNodes, setWires, issues, navigate, warnings } = state
  function replace(nextNodes: StageNode[], nextWires: Wire[]) {
    setNodes(nextNodes)
    setWires(nextWires)
  }
  const [provider, setProvider] = useState(initial.providerPreference ?? '')
  const [areaStage, setAreaStage] = useState<string>()
  const [target, setTarget] = useState<Omit<InputBinding, 'artifactId'>>()
  const dialog = useRef<HTMLDialogElement>(null)
  const document = pipeline.definition
  const layout = useMemo(() => Object.fromEntries(nodes.map(node => [node.id, node.position])), [nodes])
  const inputBindings = useMemo(() => {
    const stages = new Set(document.stages.map(stage => stage.id))
    return inputs.filter(item => stages.has(item.stageId))
  }, [inputs, document.stages])
  const capability = document.stages.find(s => s.reference.kind === 'capability')?.reference.id.value
  const uploads = document.inputs.map(input => input.type).filter(type => type.startsWith('UPLOADED_'))
  const matchingProviders = capability ? compatible(catalogue.providers.filter(p => p.capability === capability), uploads) : []
  const unavailable = document.stages.map(stage => catalogue.unavailableReaders?.[stage.reference.id.value]).find(Boolean)
  const selectedProvider = capability
    ? matchingProviders.find(p => provider ? p.id === provider : p.defaultProvider)
    : undefined
  const engineReady = !capability || !!selectedProvider?.ready
  const [labels, setLabels] = useState(initial.outputLabels ?? {})
  const outputLabels = useMemo(() => Object.fromEntries(document.results.filter(r => Object.hasOwn(labels,r.name)
    && labels[r.name].trim()).map(r => [r.name, labels[r.name].trim()])), [document.results, labels])
  const { display, conflicts } = useMemo(() => draftLabels(document, outputLabels), [document, outputLabels])
  const selected = state.selected
  const pendingLabel = useRef<string | null>(null)
  function focusLabel(name: string, stage: string) {
    pendingLabel.current = name
    setGuided(false)
    state.selectStage(stage)
  }
  function duplicate(node: StageNode) {
    const next = duplicateStage(nodes, wires, node)
    replace(next.nodes, next.wires)
    setInputs([...inputBindings, ...inputBindings.filter(i => i.stageId === node.id)
      .map(i => ({...i,stageId: next.copy.id}))])
    setLabels(outputLabels)
    state.setNeedsFit(true)
  }
  const draft = useMemo(() => draftSnapshot({
    outputLabels, document, layout, inputBindings, providerPreference: capability && provider || null,
  }), [outputLabels, document, layout, inputBindings, capability, provider])
  const { content } = draft
  const { status, flush, restoreVersion } = useDraft(initial, draft, !!state.catalogueError)
  const guard = useContext(NavigationGuard)
  useLayoutEffect(() => {
    guard.current = flush
    return () => { guard.current = undefined }
  })
  const history = useGraphHistory(nodes, wires, draft, (value, previousNodes, previousWires) => {
    clearNotice()
    runs.clearError()
    setLabels(value.outputLabels ?? {})
    setBase(value.document)
    replace(previousNodes, previousWires)
    state.setNeedsFit(true)
    setInputs(value.inputBindings)
    setProvider(value.providerPreference ?? '')
  })
  useImperativeHandle(actions, () => ({
    async restore(revision) {
      const signal = new AbortController()
      const saved = await load(initial.pipelineId, revision, signal.signal)
      const copy = restore(saved, state.choices)
      await restoreVersion(revision, next => {
        const nextDoc = { ...next.document, ...graph(copy.nodes, copy.wires) }
        runs.clearError()
        setLabels(next.outputLabels ?? {})
        setBase(nextDoc)
        replace(copy.nodes, copy.wires)
        state.setNeedsFit(true)
        setInputs(next.inputBindings)
        setProvider(next.providerPreference ?? '')
        setGuided(false)
        return {
          outputLabels: next.outputLabels ?? {}, document: nextDoc,
          layout: Object.fromEntries(copy.nodes.map(n => [n.id, n.position])),
          inputBindings: next.inputBindings,
          providerPreference: next.providerPreference,
        }
      })
    },
    focus(stage) {
      const node = nodes.find(candidate => candidate.id === stage)
      if (!node) return
      navigate({ stage })
      return stageName(node)
    },
  }))
  const [details, showDetails] = useState(false)
  const conflict = status === 'Conflict'
  const paired = !Object.keys(document.parameters).length && nodes.some(n => n.id === 'ingest-before')
    ? datedGraph(nodes, wires, catalogue) : undefined
  const rawModel = guided && !Object.keys(document.parameters).length ? paired ?? guidedGraph(nodes, wires, catalogue) : undefined
  // Legacy two-stage ingest -> prepare ("EXPLORE") projects open as read-only custom workflows
  // so old records remain usable without re-introducing "Explore image only" into Guided.
  const binding = (id: string) => inputBindings.find(b => b.stageId === id && b.portName === 'upload')?.artifactId
  const stageFor = (id: string, role = 'before') => paired ? id + '-' + role : id
  const paths = paired ?? rawModel
  const shared = !paths?.coarse || ['before', 'after'].every(role =>
    binding(stageFor(paths.ingest.id, role)) === binding(stageFor(paths.coarse!.ingest.id, role)))
  const model = rawModel && !rawModel.explore && shared ? rawModel : undefined
  const product = model && model.ingest.data.template.ports.some(p => p.type === 'UPLOADED_PRODUCT')
  const firstId = paired ? binding('ingest-before') : model ? binding(model.ingest.id) : undefined
  const rasterSource = useSources(firstId && !paired && !product ? [firstId] : [], registerImage)
  const first = paired || product ? state.productSource(firstId) : rasterSource(firstId)
  const later = state.productSource(paired ? binding('ingest-after') : undefined)
  const source = { ...first, image: commonOperations(first.image, later.image) }
  const dateError = paired && !first.loading && !later.loading && (!shared
    ? 'Choose the same Before and After products on both resolution grids.'
    : pairIssue(first.image, later.image)
    || (first.image?.product && later.image?.product && first.image.product.acquiredAt >= later.image.product.acquiredAt
      ? 'Choose the earlier product for Before.' : undefined))
  const area = model?.ingest.data.parameters
  const mirrored = !!paired && shared
  const areas = useMemo(() => readerAreas(document, mirrored), [document, mirrored])
  const readerSource = (stage: string) => state.productSource(binding(stage))
  const areaIssues = guided ? [] : [...areas].flatMap(([id, path]) => {
    if (mirrored && id !== path.reference) return []
    const source = readerSource(path.reference)
    const second = path.later ? readerSource(path.later) : undefined
    const parameters = nodes.find(n => n.id === id)?.data.parameters
    const message = source.error || second?.error || (!source.image?.product || second && !second.image?.product
      ? 'Waiting for satellite images.'
      : !parameters || !isRegion(parameters) ? 'Set the analysis area.'
      : areaSelection(source.image.product, path.analyses, parameters, second?.image?.product).error)
    return message ? [{ id, message }] : []
  })
  const invalidRegion = guided ? product && (!source.image?.product || !area || !isRegion(area)
    || !!areaSelection(source.image.product, Object.values(model.branches).map(b => b.choice.key), area, later.image?.product).error)
    : areaIssues.length > 0

  function replaceBasic(nextNodes: StageNode[], nextWires: Wire[]) {
    if (!model) return
    if (paired) {
      const next = expandDates({ nodes: nextNodes, wires: nextWires }, catalogue, { nodes, wires })
      const bindings = next.nodes.filter(n => n.data.inputs.upload).flatMap(n => {
        const artifactId = binding(n.id.endsWith('-after') ? 'ingest-after' : 'ingest-before')
        return artifactId ? [{ stageId: n.id, portName: 'upload', artifactId }] : []
      })
      setInputs(bindings)
      replace(next.nodes, next.wires)
      state.setNeedsFit(true)
      return
    }
    const upload = binding(model.ingest.id)
    const next = inputBindings.filter(b => nextNodes.some(n => n.id === b.stageId))
    if (upload) {
      for (const node of nextNodes) {
        if (node.data.template.id === model.ingest.data.template.id && !binding(node.id)) {
          next.push({ stageId: node.id, portName: 'upload', artifactId: upload })
        }
      }
    }
    setInputs(next)
    replace(nextNodes, nextWires)
  }
  const readOnly = guided && !model
  const unsupported = nodes.some(n => Object.values(n.data.template.parameterSchema)
    .some(spec => !['STRING','INTEGER','NUMBER','BOOLEAN'].includes(spec.type)))
  const stageName = (node: StageNode) => String(node.data.parameters.operation || node.data.template.label)
  const incomplete = nodes.flatMap(node => {
    const { id, data } = node
    const port = data.template.ports.find(p => p.required && p.direction === 'INPUT'
      && !data.inputs[p.name] && !wires.some(w => w.target === id && w.targetHandle === p.name))
    if (port) {
      const hint = port.type === 'PREPARED_RASTER' && nodes.some(n => n.data.template.id === 'raster.prepare')
        ? 'Choose Prepare raster.' : 'Choose a source.'
      return [{ id, field: 'ports/' + id + '/' + port.name, message: stageName(node) + ' needs ' + port.name + ' input. ' + hint }]
    }
    const parameter = Object.entries(data.template.parameterSchema).find(([name, field]) =>
      field.required && field.defaultValue == null && data.parameters[name] == null)
    return parameter ? [{ id, field: 'parameters/' + id + '/' + parameter[0],
      message: stageName(node) + ' needs a value for ' + parameter[0] + '.' }] : []
  })
  const duplicates = document.results.filter((r,i,all) => all.findIndex(other => other.name === r.name) !== i)
  const missingImages = document.inputs.filter(input => input.type.startsWith('UPLOADED_')
    && !inputBindings.some(b => b.stageId === input.target.stageId && b.portName === input.target.portName && b.artifactId))
  const blocked = !!dateError || !!later.loading || !!unavailable || !!invalidRegion || !!missingImages.length || !!conflicts.size || !!incomplete.length || !!duplicates.length || !!warnings.length || unsupported || !!state.catalogueError || !document.results.length || guided && (!model || !engineReady || !analysisState(model, source.image?.raster || source.image?.product ? source.image : undefined).runnable)

  function choose(port: Omit<InputBinding, 'artifactId'>) {
    setTarget(port)
    dialog.current?.showModal()
  }

  return (
    <>
      <div className="pipeline">
        <fieldset>
          <strong className="workflow-heading">Workflow</strong>
          <div className="mode-switch" role="group" aria-label="Workflow mode">
            <button type="button" aria-pressed={guided} onClick={() => setGuided(true)}>Basic</button>
            <button type="button" aria-pressed={!guided} onClick={() => setGuided(false)}>Advanced</button>
          </div>
          <div className="edit-actions">
            <button type="button" disabled={readOnly || !history.undo} onClick={history.undo}>Undo</button>
            <button type="button" disabled={readOnly || !history.redo} onClick={history.redo}>Redo</button>
            {!guided && selected && <button type="button" onClick={() => duplicate(selected)}>Duplicate</button>}
            {!guided && <button type="button" onClick={pipeline.check}>Check</button>}
            <button type="button" aria-expanded={details} onClick={() => showDetails(!details)}>Details</button>
          </div>
          <button type="button" onClick={() => { void state.refresh(); rasterSource().retry(); later.retry() }}>Refresh catalogue</button>
          <span className="toolbar-spacer" aria-hidden="true" />
          <span className="save-status" role="status"
            data-saved={status === 'Saved'}
            data-state={conflict ? 'conflict' : status === 'Save failed' ? 'error' : undefined}>
            {status}
          </span>
          {!guided && document.inputs.filter(input => input.type.startsWith('UPLOADED_')
            && (!mirrored || !input.name.endsWith('-20'))).map(input => {
            const port = input.target
            const bound = inputBindings.find(b => b.stageId === port.stageId && b.portName === port.portName)
            const reader = nodes.find(n => n.id === port.stageId && input.type === 'UPLOADED_PRODUCT')
            const path = areas.get(port.stageId)
            const date = paired && readerSource(port.stageId).image?.product?.acquiredAt.slice(0, 10)
            return (
              <div key={JSON.stringify(port)} className="input-actions">
                <button type="button" className="outline" onClick={() => choose(port)}>
                  {bound ? 'Change' : 'Choose'} {input.name}{date && ' · ' + date}
                </button>
                {reader && path && bound && (!mirrored || input.name === 'before') && <>
                  <button type="button" aria-haspopup="dialog" onClick={() => setAreaStage(reader.id)}>Edit area</button>
                  {/* A mirrored pair can have no selected indices. A custom comparison can be ineligible for Basic. */}
                  {areaStage === reader.id && <AdvancedArea source={readerSource(path.reference)}
                    later={path.later ? readerSource(path.later) : undefined} analyses={path.analyses}
                    paired={!!paired || nodes.some(n => n.data.template.id === 'index-change')}
                    initial={isRegion(reader.data.parameters) ? reader.data.parameters : undefined}
                    close={area => {
                      setAreaStage(undefined)
                      if (area) setNodes(nodes.map(n => n === reader || mirrored && areas.has(n.id) ? { ...n, data: { ...n.data, parameters: area } } : n))
                    }} />}
                </>}
              </div>
            )
          })}
          <ProjectRunForm readOnly={readOnly} guided={guided} providers={matchingProviders} uploads={uploads} capability={capability} choice={provider}
            change={setProvider} run={() => runs.start(flush)} disabled={runs.busy || conflict || blocked} />
        </fieldset>

        {!guided && <div className="graph-summary">
          <span>{counts(nodes.length, wires.length, document.results.length)}</span>
          {selected && document.results.filter(r => r.source.stageId === selected.id).map((r,i) =>
          <label className="output-label" key={i}>Output label ({r.name})
            <input maxLength={120} aria-invalid={conflicts.has(r.name)}
              ref={input => {
                if (input && pendingLabel.current === r.name) {
                  pendingLabel.current = null
                  input.select()
                }
              }}
              placeholder={outputLabel(r.name, String(selected.data.parameters.operation ?? ''))}
              value={outputLabels[r.name] === outputLabel(r.name) && outputLabels[r.name] !== display.get(r.name)
                ? display.get(r.name) : Object.hasOwn(labels, r.name) ? labels[r.name] : ''}
              onChange={e => setLabels({...labels,[r.name]: e.target.value})} />
          </label>)}
        </div>}
        {!guided && missingImages.length > 0 && <div className="feedback" role="status">
          {missingImages.map(input => <button key={input.name} onClick={() => choose(input.target)}>
            Choose {input.name} to run this workflow
          </button>)}
        </div>}
        {conflicts.size > 0 && <div className="feedback" role="alert">
          Use distinct output labels before running.{' '}
          {document.results.filter(r => conflicts.has(r.name)).map((r, i) =>
            <button key={i} onClick={() => focusLabel(r.name, r.source.stageId)}>
              Edit {r.name} ({display.get(r.name)})
            </button>)}
        </div>}
        {!guided && (incomplete.length > 0 || duplicates.length > 0) && <div className="feedback">
          {incomplete.map(n => <button key={n.id} onClick={() => navigate({ stage: n.id, field: n.field })}>{n.message}</button>)}
          {duplicates.map((r,i) => <button key={i} onClick={() => navigate({stage:r.source.stageId})}>Duplicate result name: {r.name}</button>)}
        </div>}
        {unsupported && <p role="alert">Unsupported setting type. Check the stage settings.</p>}
        {details && <pre>{JSON.stringify(content, null, 2)}</pre>}
        {unavailable && <p role="alert" className="feedback">Reader unavailable. {unavailable}</p>}
        {capability && !readOnly && !engineReady && (
          <p role="alert" className="feedback">
            {selectedProvider?.reason || 'Choose a compatible processing engine before running.'}
          </p>
        )}
        {!guided && pipeline.feedback && (
          <p className="feedback" role={pipeline.feedback.error ? 'alert' : 'status'}>
            {pipeline.feedback.issues?.length ? pipeline.feedback.issues.map((issue, index) => {
              const target = issues.targets.get(issue.location)
              const stage = nodes.find(node => node.id === target?.stage)
              return target && stage
                ? <button type="button" key={index} onClick={() => navigate(target)}>
                  {stageName(stage)} ({stage.id}) · {issue.message}
                </button>
                : <span key={index}>{issue.message} </span>
            }) : pipeline.feedback.message}
          </p>
        )}
        {!guided && warnings.map(({ wire, message }) => (
          <div className="wire-error" key={wire.id}>
            <span>{wire.source} to {wire.target}: {message}</span>
            <button type="button" onClick={() => navigate({ stage: wire.target, field: 'ports/' + wire.target + '/' + wire.targetHandle })}>
              Edit connection
            </button>
            <button type="button" onClick={() => setWires(current => current.filter(w => w.id !== wire.id))}>Disconnect</button>
          </div>
        ))}
        {status === 'Save failed' && (
          <p role="alert" className="feedback">
            Local changes are still here.{' '}
            <button type="button" className="outline" onClick={() => void flush().catch(() => {})}>Retry save</button>
          </p>
        )}
        {(conflict || state.catalogueError) && (
          <p role="alert" className="feedback">
            {state.catalogueError
              ? `${state.catalogueError} Autosave paused. Refresh the catalogue to resume.`
              : 'Another tab saved a newer draft.'}{' '}
            <a download="draft.json" href={'data:application/json;charset=utf-8,' + encodeURIComponent(draft.key)}>
              Download local changes
            </a>{' '}
            <button type="button" className="outline" onClick={() => window.location.reload()}>Reload saved draft</button>
          </p>
        )}
        {dateError && <p role="alert" className="feedback">{dateError}</p>}
        {areaIssues.map(({ id, message }) => <p key={id} role="status" className="feedback">
          {id} · {message}
        </p>)}
        {runs.error && <p role="alert" className="feedback">{runs.error}</p>}
        <dialog ref={dialog} aria-label="Choose an image" onClose={() => setTarget(undefined)}>
          <div className="dialog-heading">
            <h2>Choose source image</h2>
            <button type="button" className="close" onClick={() => dialog.current?.close()}>Cancel</button>
          </div>
          {target && (
            <ImagePicker reader={nodes.find(n => n.id === target.stageId)?.data.template.id}
              accept={document.inputs.find(i => i.target.stageId === target.stageId
              && i.target.portName === target.portName)?.type} onConfirm={(upload, detail, chosenDisplay) => {
              if (detail.raster && chosenDisplay) {
                saveBandDisplay(
                  bandDisplayKeys({ projectId, itemId: detail.item.itemId, uploadId: detail.item.uploadId }),
                  normalizeBandDisplay(chosenDisplay, detail.raster.bandNames),
                )
              }
              clearNotice()
              runs.clearError()
              const ports = mirrored ? document.inputs.filter(i => i.target.stageId.endsWith(
                target.stageId.endsWith('-after') ? '-after' : '-before')).map(i => i.target) : model?.coarse ? [target, {stageId: model.coarse.ingest.id, portName: 'upload'}] : [target]
              setInputs(previous => [
                ...previous.filter(b => !ports.some(p => b.stageId === p.stageId && b.portName === p.portName)),
                ...ports.map(p => ({ ...p, artifactId: upload.artifactId })),
              ])
              dialog.current?.close()
            }} />
          )}
        </dialog>
      </div>

      {guided && (model ? (
        <GuidedWorkflow projectId={projectId} model={model} source={source} replace={replaceBasic}
          later={paired ? later : undefined}
          choose={role => choose({ stageId: stageFor(model.ingest.id, role), portName: 'upload' })}
          runAction={{ run: () => runs.start(flush), disabled: runs.busy || conflict || blocked, busy: runs.busy }} />
      ) : (
        <section className="sheet">
          <h2>{rawModel?.explore ? 'Image preparation workflow' : 'Custom workflow'}</h2>
          <p>
            {rawModel?.explore
              ? 'This saved workflow only prepares the image. Open Advanced to edit it or switch to index analyses.'
              : 'Read-only in Basic. Open Advanced to edit these stages, connections or settings.'}
          </p>
          <p className="mono">{counts(nodes.length, wires.length, document.results.length)}</p>
          <div>
            <button type="button" className="primary" onClick={() => setGuided(false)}>Open Advanced</button>
          </div>
          <StageList nodes={nodes} wires={wires} labels={display} />
        </section>
      ))}
    </>
  )
}

type EditorData = { initial: Draft, catalogue: Catalogue, nodes: StageNode[], wires: Wire[], unavailable?: string }

function LockedDraft({ draft, message, retry }: { draft: Draft, message: string, retry: () => void }) {
  return <section className="sheet">
    <h2>Read-only workflow</h2>
    <p role="alert">{message} The saved draft is unchanged.</p>
    <a download="draft.json" href={draftPath(draft.projectId)}>Download draft</a>
    <div><button type="button" className="outline" onClick={retry}>Retry project</button></div>
    <ol>{draft.document.stages.map(stage => <li key={stage.id}>
      <strong>{stage.id} · {stage.reference.id.value}</strong>
      <pre>{JSON.stringify(stage.parameters, null, 2)}</pre>
    </li>)}</ol>
    <details><summary>Saved connections, inputs and outputs</summary>
      <pre>{JSON.stringify(draft, null, 2)}</pre>
    </details>
  </section>
}

function EditableDraft({ projectId, data, actions, runs, guided, setGuided, clearNotice }: {
  clearNotice: () => void
  projectId: string
  data: EditorData
  actions: Ref<EditorActions>
  runs: Runs
  guided: boolean
  setGuided: (value: boolean) => void
}) {
  const [base, setBase] = useState(data.initial.document)
  const [inputs, setInputs] = useState(data.initial.inputBindings)
  return (
    <Workflow catalogue={data.catalogue} project={{
      guided, bindings: inputs, initial: base, nodes: data.nodes, wires: data.wires,
      toolbar: state => (
        <Controls projectId={projectId} inputs={inputs} setInputs={setInputs} guided={guided} setGuided={setGuided} state={state}
          initial={data.initial} actions={actions} setBase={setBase} clearNotice={clearNotice} runs={runs} />
      ),
    }} />
  )
}

function Workspace({ summary, route }: { summary: ProjectSummary, route: ProjectRoute }) {
  const [guided, setGuided] = useState(summary.workflowMode !== 'ADVANCED')
  const actions = useRef<EditorActions>(null)
  const [notice, setNotice] = useState('')
  const project = summary.projectId
  const runs = useProjectRuns(project, summary.pipelineId, route.job)
  const loadEditor = useCallback(async (signal: AbortSignal): Promise<EditorData> => {
    const [initial, catalogue] = await Promise.all([getDraft(project, signal), getCatalogue(signal)])
    if (initial.pipelineId !== summary.pipelineId) throw new Error('The draft belongs to another project.')
    try {
      const { nodes, wires } = restore(initial.document, templates(catalogue))
      return { initial, catalogue, wires,
        nodes: nodes.map(node => ({ ...node, position: initial.layout[node.id] ?? node.position })) }
    } catch (error) {
      return { initial, catalogue, wires: [], nodes: [],
        unavailable: error instanceof Error ? error.message : 'Unavailable workflow contract.' }
    }
  }, [project, summary.pipelineId])
  const editor = useResource(loadEditor)
  return (
    <>
      <ProjectHeader route={route} name={summary.displayName}
        job={runs.checking || runs.lookupError ? undefined : runs.selected} />
      <div className="project-body" hidden={route.tab !== 'workflow'}>
        {notice && (
          <div className="status-banner" role="status">
            <span>{notice}</span>
            <button type="button" className="outline banner-end" onClick={() => setNotice('')}>Dismiss</button>
          </div>
        )}
        {editor.result.status === 'error' ? (
          <section className="sheet">
            <p role="alert">{editor.result.message}</p>
            <p>Your draft is unchanged. Saved runs are available in Activity and Results.</p>
            <a download="draft.json" href={draftPath(project)}>Download draft</a>
            <div><button type="button" className="outline" onClick={editor.retry}>Retry project</button></div>
          </section>
        ) : (
          <Resource label="workflow" {...editor}>
            {data => data.unavailable ? <LockedDraft draft={data.initial} message={data.unavailable} retry={editor.retry} /> : <EditableDraft projectId={project} data={data} actions={actions} runs={runs} guided={guided} setGuided={setGuided}
              clearNotice={() => setNotice('')} />}
          </Resource>
        )}
      </div>
      {route.tab === 'activity' && (
        <Activity project={project} runs={runs}
          editorReady={editor.result.status === 'ready' && !editor.result.data.unavailable}
          restore={async revision => {
            if (!actions.current) throw new Error('The editor is unavailable.')
            await actions.current.restore(revision)
            if (!actions.current) return
            setNotice(`Version ${revision} copied. Choose input files and review the engine. Undo restores your previous draft.`)
            location.hash = projectLink(project)
          }}
          fix={(stage, reason, revision) => {
            setGuided(false)
            const found = stage && actions.current?.focus(stage)
            const hint = found ? `Review ${found} (${stage}) inputs and settings.` : 'Check the current workflow and engine.'
            setNotice(`Version ${revision} failed. ${reason} ${hint} Run analysis starts a new run.`)
            location.hash = projectLink(project)
          }} />
      )}
      {route.tab === 'results' && <ProjectMonitor runs={runs} route={route} />}
    </>
  )
}

export default function ProjectEditor({ route }: { route: ProjectRoute }) {
  const id = route.id
  const load = useCallback((signal: AbortSignal) => getProject(id, signal), [id])
  const resource = useResource(load)
  if (resource.result.status === 'error') {
    return (
      <section className="sheet">
        <h1>Could not load project</h1>
        <p role="alert">{resource.result.message.includes('HTTP 404') ? 'This project could not be found.' : resource.result.message}</p>
        <div className="project-card-links">
          <button type="button" className="outline" onClick={resource.retry}>Retry project</button>
          <a href="#/projects">Back to projects</a>
        </div>
      </section>
    )
  }
  return (
    <Resource label="project" {...resource}>
      {data => <Workspace route={route} summary={data.project} />}
    </Resource>
  )
}
