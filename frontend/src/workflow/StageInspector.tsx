import { useReactFlow } from '@xyflow/react'
import { makesCycle } from './graph'
import { bundleIndex, compatible, suggestions } from './guidance'
import { ParameterField } from './Stage'
import type { WorkflowGraph } from './useWorkflowGraph'

export function StageInspector({ state }: { state: WorkflowGraph }) {
  const { selected, nodes, wires, inspector, canvas, setNodes, catalogue, issues, update,
    choices, setWires, link, add } = state
  const { deleteElements } = useReactFlow()
  if (!selected) return null
  return (
    <aside className="stage-inspector" aria-label="Stage settings" ref={inspector} tabIndex={-1}>
      <div className="inspector-head">
        <div>
          <h3>{selected.data.template.label}</h3>
          <small className="mono">{selected.id}</small>
        </div>
        <button type="button" className="close-btn" aria-label="Close stage settings" onClick={() => {
          canvas.current?.querySelector<HTMLElement>('.react-flow__node.selected')?.focus()
          setNodes(current => current.map(node => node.selected ? { ...node, selected: false } : node))
        }}>
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
            <path d="M18 6 6 18M6 6l12 12" />
          </svg>
        </button>
      </div>
      <small>
        {catalogue.plugins.find(plugin => plugin.id === selected.data.template.id)?.description
          ?? (selected.data.template.id === 'raster.prepare' && 'Prepare the source image for band math or point sampling.')}
      </small>

      {Object.entries(selected.data.template.parameterSchema).map(([name, spec]) => {
        const key = `parameters/${selected.id}/${name}`
        const error = issues.fields.get(key)?.join(' ')
        return (
          <div key={name} data-field={key}>
            {!['BOOLEAN','INTEGER','NUMBER','STRING'].includes(spec.type) ? <p role="alert">Unsupported setting: {name} ({spec.type})</p> :
            <ParameterField reasons={state.operationReasons} stageId={selected.data.template.id} errorId={error ? key : undefined}
              name={name} spec={spec} value={selected.data.parameters[name]}
              change={value => {
                const parameters = { ...selected.data.parameters }
                if (value === undefined) delete parameters[name]
                else parameters[name] = value
                update({ parameters })
              }} />}
            {error && <span id={key} className="field-error">{error}</span>}
          </div>
        )
      })}

      {selected.data.template.ports.map(port => {
        const field = `ports/${selected.id}/${port.name}`
        const error = issues.fields.get(field)?.join(' ')
        const feedback = { 'aria-invalid': !!error, 'aria-describedby': error ? field : undefined }
        const input = port.direction === 'INPUT'
        const key = input ? 'inputs' : 'results'
        const binding = Object.hasOwn(selected.data[key], port.name) ? selected.data[key][port.name] : ''
        const incoming = wires.find(wire =>
          wire.target === selected.id && wire.targetHandle === port.name)
        const index = bundleIndex(selected.data.template, port)
        const sources = input ? nodes.filter(node => node.id !== selected.id).flatMap(node =>
          node.data.template.ports.filter(output => output.direction === 'OUTPUT').map(output => {
            const operation = node.data.parameters.operation
            const supported = selected.data.template.id !== 'index-change' || node.data.template.id === 'band-math'
            const valid = supported && !(index && node.data.template.id === 'index-change') &&
              !makesCycle(wires, node.id, selected.id) && compatible(output, port, catalogue.compatibility)
            const matches = valid &&
              (!index || node.data.template.id !== 'band-math' || operation === index)
            const value = JSON.stringify([node.id, output.name])
            return {
              matches, valid, node, output, option: (
                <option key={value} value={value}>
                  {node.data.template.label}{operation ? ` (${operation})` : ''} ({node.id})
                </option>
              ),
            }
          })) : []
        const available = sources.filter(source => source.matches)
        const adjacent = suggestions(selected.data.template, port, choices, catalogue.compatibility)
        const options = adjacent.filter(item => input || !item.operation || item.operation === selected.data.parameters.operation)
        return (
          <div className="binding" key={port.name} data-field={field}>
            <strong>{input ? 'Input' : 'Output'}: {port.name}{input && port.required && ' *'}</strong>
            <small className="mono">{port.type}</small>
            {error && <span className="field-error" id={field}>{error}</span>}
            {!input && wires.filter(wire => wire.source === selected.id && wire.sourceHandle === port.name)
              .map(wire => (
                <button type="button" key={wire.id} className="destination" onClick={() => state.navigate({
                  stage: wire.target, field: 'ports/' + wire.target + '/' + wire.targetHandle,
                })}>
                  Connected to {wire.target} ({wire.targetHandle})
                </button>
              ))}
            {!input && !adjacent.length && <small>No further stage accepts this output.</small>}
            {input && (
              <label>
                Source
                <select {...feedback} name={`source-${port.name}`} aria-label={`Source for ${port.name}`}
                  disabled={!!binding}
                  value={incoming ? JSON.stringify([incoming.source, incoming.sourceHandle]) : ''}
                  onChange={({ target }) => {
                    if (!target.value) {
                      setWires(current => current.filter(wire => wire.id !== incoming?.id))
                      return
                    }
                    const [source, handle] = JSON.parse(target.value) as [string, string]
                    link(selected.id, port.name, source, handle)
                  }}>
                  <option value="">No connection</option>
                  {available.map(source => source.option)}
                  {sources.some(source => source.valid && !source.matches) && (
                    <optgroup label="Other compatible outputs">
                      {sources.filter(source => source.valid && !source.matches).map(source => source.option)}
                    </optgroup>
                  )}
                  {sources.some(source => !source.valid) && (
                    <optgroup label="Incompatible data type" disabled>
                      {sources.filter(source => !source.valid).map(source => source.option)}
                    </optgroup>
                  )}
                </select>
              </label>
            )}
            {(!input || (!incoming && !binding)) && adjacent.length > 0 && (
              <div className="neighbors">
                {input && available.length > 0 && (
                  <>
                    <small>Connect an existing stage</small>
                    {available.map(({ node, output }) => (
                      <button type="button" key={node.id + ':' + output.name}
                        onClick={() => link(selected.id, port.name, node.id, output.name)}>
                        Use {node.data.template.label} ({node.id})
                      </button>
                    ))}
                  </>
                )}
                <small>{input ? 'Add before' : 'Add after'} (connects automatically)</small>
                {!options.length && <small>Choose an operation to connect a result bundle.</small>}
                {options.map(({ choice, other, operation }) => (
                  <button type="button" key={choice.kind + choice.id + other.name}
                    onClick={event => add(choice, event.detail === 0, {
                      before: input, port: port.name, other: other.name, operation: input ? operation : undefined,
                    })}>
                    {choice.label}{choice.id === 'index-change' && ' · ' + other.name}{operation ? ` (${operation})` : ''}
                  </button>
                ))}
              </div>
            )}
            {(!input || !incoming) && (
              <label>
                {input ? 'External input name' : 'Terminal result name'}
                <input {...feedback} name={`binding-${port.name}`} autoComplete="off"
                  aria-label={`${input ? 'External input' : 'Terminal result'} name for ${port.name}`}
                  value={binding} placeholder={input ? 'image…' : 'analysis…'}
                  onChange={event => update({
                    [key]: { ...selected.data[key], [port.name]: event.target.value },
                  })} />
                <small>
                  {input
                    ? adjacent.length ? 'Leave blank when connecting a stage. Otherwise, name the input to supply at run time.'
                      : 'Name the input so you can select the file when you run the workflow.'
                    : 'Name at least one output in the workflow to view results. Separate aliases with commas.'}
                </small>
              </label>
            )}
          </div>
        )
      })}
      <button type="button" className="danger remove-stage" onClick={() => void deleteElements({ nodes: [selected] })}>
        Remove stage
      </button>
    </aside>
  )
}
