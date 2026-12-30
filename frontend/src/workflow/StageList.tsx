import { resultNames, type StageNode, type Wire } from './graph'
import { StageIcon } from './StageIcon'

export function StageList({ nodes, wires, select, labels }: {
  labels?: Map<string, string>
  nodes: StageNode[], wires: Wire[], select?: (id: string) => void
}) {
  const incoming = new Map<string, string[]>()
  for (const wire of wires) {
    const list = incoming.get(wire.target) ?? []
    list.push(wire.source + ' → ' + wire.targetHandle)
    incoming.set(wire.target, list)
  }
  return <ul className="stage-list" aria-label="Workflow steps">
    {nodes.map(({ id, data }) => {
      const sources = [...Object.values(data.inputs), ...(incoming.get(id) ?? [])].filter(Boolean)
      const results = Object.values(data.results).filter(Boolean).flatMap(resultNames).map(name => labels?.get(name) ?? name)
      const content = <>
        <StageIcon template={data.template} />
        <span>
          <strong>{data.template.label}{data.parameters.operation && ' · ' + data.parameters.operation}</strong>
          <small>{id}</small>
          {!!sources.length && <small>From {sources.join(', ')}</small>}
          {!!results.length && <small>Results · {results.join(', ')}</small>}
        </span>
      </>
      return <li key={id}>{select
        ? <button onClick={() => select(id)}>{content}</button>
        : <div>{content}</div>}</li>
    })}
  </ul>
}
