import assert from 'node:assert/strict'
import axe from 'axe-core'

export async function audit(page, state) {
  if (!await page.evaluate(() => !!window.axe)) await page.addScriptTag({ content: axe.source })
  const findings = await page.evaluate(async () => {
    const { violations } = await window.axe.run(document, {
      runOnly: { type: 'tag', values: ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'] },
    })
    return violations.map(({ id, nodes }) => ({
      id, count: nodes.length, target: nodes[0].target, details: nodes[0].failureSummary,
    }))
  })
  assert.deepEqual(findings, [], `${state}: ${JSON.stringify(findings)}`)
}
