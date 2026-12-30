import ImagePicker from './library/ImagePicker'
import { renderToStaticMarkup } from 'react-dom/server'
import { expect, it } from 'vitest'
import App from './App'
import { parseRoute, projectLink } from './workspace/navigation'

it('offers upload and library selection before confirmation', () => {
  const picker = renderToStaticMarkup(<ImagePicker onConfirm={() => {}} />)
  expect(picker).toContain('type="file"')
  expect(picker).toContain('Choose from Data Library')
  expect(picker).toMatch(/<button[^>]*disabled/)
  expect(picker).not.toContain('Use this image')
})

it.each(['#editor', '#jobs', '#results', '#run', '#catalogue', '#execution-0', '#editor?file=x'])(
  'rejects retired standalone route %s', hash => {
    expect(parseRoute(hash)).toEqual({ page: 'missing' })
    expect(parseRoute(hash, '?project=00000000-0000-4000-8000-000000000001')).toEqual({ page: 'missing' })
  },
)

it('opens projects first with links to new projects and the library', () => {
  const html = renderToStaticMarkup(<App />)
  expect(html).toContain('Loading projects')
  expect(html).toContain('#/projects/new')
  expect(html).toContain('#/library')
  expect(html).not.toContain('href="#editor"')
  expect(html).not.toContain('Job ID')
})

it('round trips a project and its specific run and rejects malformed links', () => {
  const id = '00000000-0000-4000-8000-000000000001'
  const job = '00000000-0000-4000-8000-000000000002'
  for (const tab of ['activity', 'results'] as const) {
    expect(parseRoute(projectLink(id, tab, job))).toEqual({ page: 'project', id, tab, job })
  }
  expect(parseRoute('', '?project=' + id)).toEqual({ page: 'project', id, tab: 'workflow' })
  for (const hash of ['#/projects/invalid', projectLink(id, 'results', 'bad'), projectLink(id) + '/' + job]) {
    expect(parseRoute(hash).page).toBe('missing')
  }
})
