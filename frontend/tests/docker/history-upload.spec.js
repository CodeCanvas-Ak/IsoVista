import {readFile} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'
import {expect, test} from '@playwright/test'

const cases = [
  {
    name: 'accepts a valid SI history',
    history: fileURLToPath(new URL('../../../benchmarks/regression/si-valid-accept/history.txt', import.meta.url)),
    status: 'Finished',
    label: 'All checks accepted',
    verdict: 'accept',
  },
  {
    name: 'rejects a recorded SI anomaly and serves the original DOT',
    history: fileURLToPath(new URL('../../../examples/histories/dgraph_si.txt', import.meta.url)),
    status: 'Finished',
    label: 'Violations found',
    verdict: 'reject',
  },
  {
    name: 'reports an invalid history as a failed run',
    history: {name: 'invalid-history.txt', mimeType: 'text/plain', buffer: Buffer.from('invalid history line\n')},
    status: 'Failed',
    label: 'Failed',
  },
]

function postResponse(page, path) {
  return page.waitForResponse(response =>
    response.request().method() === 'POST' && new URL(response.url()).pathname === path,
  )
}

for (const scenario of cases) {
  test(scenario.name, async ({page, request}) => {
    await page.goto('/#/configuration')
    await page.locator('.el-carousel__arrow--right').click()
    await page.locator('.el-switch').filter({hasText: 'Skip Generator'}).click()
    const [upload] = await Promise.all([
      postResponse(page, '/upload/'),
      page.locator('input[type=file]').setInputFiles(scenario.history),
    ])
    expect(upload.ok()).toBe(true)
    const {upload_id: uploadId} = await upload.json()
    expect(uploadId).toBeTruthy()
    await expect(page.locator('.el-upload-list__item.is-success')).toHaveCount(1)

    const [submission] = await Promise.all([
      postResponse(page, '/run'),
      page.getByRole('button', {name: 'Start', exact: true}).click(),
    ])
    expect(submission.ok()).toBe(true)
    expect(submission.request().postDataJSON().upload_id).toBe(uploadId)
    const {run_uid: uid} = await submission.json()
    expect(uid).toMatch(/^run_/)
    await page.waitForURL('**/#/runs')

    const runURL = new URL(`/run/${encodeURIComponent(uid)}`, submission.url()).href
    await expect.poll(async () => {
      const response = await request.get(runURL)
      return response.ok() ? (await response.json())?.status : response.status()
    }, {timeout: 60_000, message: `Wait for archived run ${uid}`}).toMatch(/^(Finished|Failed|Stopped)$/)
    const run = await (await request.get(runURL)).json()
    expect(run.status).toBe(scenario.status)
    expect(run.checker_results ?? []).toEqual(scenario.verdict
      ? [expect.objectContaining({checker: 'PolySI', status: scenario.verdict})]
      : [])

    await page.goto(`/#/run_view/${encodeURIComponent(uid)}`)
    await expect(page.getByText(scenario.label, {exact: true})).toBeVisible()
    expect(run.bug_count).toBe(scenario.verdict === 'reject' ? 1 : 0)
    if (scenario.verdict !== 'reject') return

    const bugsURL = new URL('/bug_list', submission.url()).href
    const bugs = await (await request.get(bugsURL)).json()
    const matchingBugs = bugs.filter(bug => bug.bug_uid?.startsWith(`${uid}:`))
    expect(matchingBugs).toHaveLength(1)
    const bugId = encodeURIComponent(matchingBugs[0].bug_uid)
    await page.goto(`/#/bug_view/${bugId}`)
    await expect(page.getByRole('region', {name: 'Dependency graph'}).getByRole('status'))
      .toContainText('Counterexample cycle')

    const [download] = await Promise.all([
      page.waitForEvent('download'),
      page.getByRole('button', {name: 'Original DOT'}).click(),
    ])
    expect(await download.failure()).toBeNull()
    const originalDot = await request.get(new URL(`/download_dot/${bugId}`, submission.url()).href)
    expect(originalDot.ok()).toBe(true)
    expect(await readFile(await download.path())).toEqual(await originalDot.body())
  })
}
