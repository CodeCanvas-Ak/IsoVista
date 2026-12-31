import {createHash} from 'node:crypto'
import {readFile} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'
import {expect, test} from '@playwright/test'
import {unzipSync} from 'fflate'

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
    name: 'checks the PostgreSQL SER fixture with PolySER and serves its original DOT',
    history: fileURLToPath(new URL('../../../benchmarks/regression/ser-pg-reject/history.txt', import.meta.url)),
    checker: 'PolySER',
    isolation: 'POLYSI_SERIALIZABLE',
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

async function downloadBytes(page, button, filename) {
  const [download] = await Promise.all([page.waitForEvent('download'), button.click()])
  expect(await download.failure()).toBeNull()
  expect(download.suggestedFilename()).toBe(filename)
  return readFile(await download.path())
}

function archiveEntry(archive, path) {
  expect(archive[path], `Missing ZIP entry ${path}`).toBeDefined()
  return Buffer.from(archive[path])
}

function verifyRunArchive(archive, run, sourceBytes) {
  const {run_uid: uid} = run
  const metadata = JSON.parse(archiveEntry(archive, 'metadata.json').toString('utf8'))
  expect(metadata).toMatchObject({run_id: uid, status: run.status})
  expect(metadata.checker_results ?? []).toEqual(run.checker_results ?? [])

  const sourceHash = createHash('sha256').update(sourceBytes).digest('hex')
  expect(archiveEntry(archive, 'history_source.txt')).toEqual(sourceBytes)
  if (run.status === 'Failed') {
    expect(run.error).toBeTruthy()
    expect(metadata).toMatchObject({
      error: run.error,
      history_source_artifact: 'history_source.txt',
      history_source_sha256: sourceHash,
    })
    expect(archiveEntry(archive, 'output.log').toString('utf8')).toContain(`Failed: ${run.error}`)
    return null
  }

  const manifest = JSON.parse(archiveEntry(archive, 'run.json').toString('utf8'))
  expect(manifest).toMatchObject({
    run_id: uid,
    status: 'completed',
    history_type: 'text',
    history_path: 'history_source.txt',
    history_source_sha256: sourceHash,
  })
  expect(manifest.history_sha256).toMatch(/^[a-f0-9]{64}$/)
  expect(manifest.artifacts).toContain('history_source.txt')
  expect(manifest.checker_results).toEqual(run.checker_results.map(check => expect.objectContaining({
    checker: check.checker, isolation: check.isolation, status: check.status,
  })))
  return manifest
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

    if (scenario.checker === 'PolySER') {
      await page.locator('.el-carousel__arrow--right').click()
      const settings = page.locator('.el-carousel__item').filter({hasText: 'Checker Setting'})
      await settings.locator('.el-select').click()
      await page.getByRole('option', {name: 'Serializable(PolySER)', exact: true}).click()
      await page.getByRole('option', {name: 'Snapshot Isolation(PolySI)', exact: true}).click()
      await page.keyboard.press('Escape')
    }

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
    if (scenario.status === 'Finished') {
      expect(run.progress).toMatchObject({finished: true, stage: 'Archive', percentage: 100})
      expect(typeof run.log_tail).toBe('string')
      expect(run.log_tail.length).toBeGreaterThan(0)
    }
    expect(run.checker_results ?? []).toEqual(scenario.verdict
      ? [expect.objectContaining({checker: scenario.checker ?? 'PolySI', status: scenario.verdict})]
      : [])

    const runRow = page.getByRole('row').filter({
      has: page.locator('td:first-child').getByText(String(run.run_id), {exact: true}),
    })
    await expect(runRow).toContainText(scenario.label)
    const runZip = unzipSync(await downloadBytes(page,
      runRow.getByRole('button', {name: 'Download', exact: true}), `run-${uid}.zip`))
    const sourceBytes = typeof scenario.history === 'string' ? await readFile(scenario.history) : scenario.history.buffer
    const manifest = verifyRunArchive(runZip, run, sourceBytes)

    await page.goto(`/#/run_view/${encodeURIComponent(uid)}`)
    const results = page.locator('.checker-results')
    await expect(results.getByText(scenario.label, {exact: true})).toBeVisible()
    if (scenario.verdict) await expect(results).toContainText(scenario.checker ?? 'PolySI')
    expect(run.bug_count).toBe(scenario.verdict === 'reject' ? 1 : 0)
    if (scenario.verdict !== 'reject') return

    const bugsURL = new URL('/bug_list', submission.url()).href
    const bugs = await (await request.get(bugsURL)).json()
    const matchingBugs = bugs.filter(bug => bug.bug_uid?.startsWith(`${uid}:`))
    expect(matchingBugs).toHaveLength(1)
    const bugUid = matchingBugs[0].bug_uid
    const bugId = encodeURIComponent(bugUid)
    await page.goto(`/#/bug_view/${bugId}`)
    await expect(page.getByRole('region', {name: 'Dependency graph'}).getByRole('status'))
      .toContainText('Counterexample cycle')

    const bugFilename = `bug-${bugUid.replace(':', '_')}`
    const dot = await downloadBytes(page, page.getByRole('button', {name: 'Original DOT'}), `${bugFilename}.dot`)
    const originalDot = await request.get(new URL(`/download_dot/${bugId}`, submission.url()).href)
    expect(originalDot.ok()).toBe(true)
    expect(dot).toEqual(await originalDot.body())

    const bugZip = unzipSync(await downloadBytes(page,
      page.getByRole('button', {name: 'Bug archive'}), `${bugFilename}.zip`))
    const bugDirectory = bugUid.slice(uid.length + 1)
    for (const file of ['bug.json', 'bug_hist.txt', 'conflict.dot']) {
      expect(archiveEntry(bugZip, file)).toEqual(archiveEntry(runZip, `${bugDirectory}/${file}`))
    }
    expect(archiveEntry(bugZip, 'conflict.dot')).toEqual(dot)
    expect(JSON.parse(archiveEntry(bugZip, 'bug.json').toString('utf8'))).toMatchObject({
      checker: scenario.checker ?? 'PolySI',
      isolation: scenario.isolation ?? 'SNAPSHOT_ISOLATION',
      status: 'reject',
      counterexample: 'conflict.dot',
      counterexample_format: 'dot',
      history_sha256: manifest.history_sha256,
    })
  })
}

test('runs a built-in fixture from the shared catalog and navigates directly to its counterexample', async ({page, request}) => {
  await page.goto('/#/configuration')
  await page.locator('.el-carousel__arrow--right').click()
  await page.locator('.el-switch').filter({hasText: 'Skip Generator'}).click()
  await page.getByRole('button', {name: 'Built-in fixture', exact: true}).click()
  await page.locator('.el-form-item').filter({hasText: 'Fixture'}).locator('.el-select').click()
  await page.getByRole('option', {name: 'regression: ser-write-skew/history.txt', exact: true}).click()

  await page.locator('.el-carousel__arrow--right').click()
  const settings = page.locator('.el-carousel__item').filter({hasText: 'Checker Setting'})
  await settings.locator('.el-select').click()
  await page.getByRole('option', {name: 'Serializable(PolySER)', exact: true}).click()
  await page.getByRole('option', {name: 'Snapshot Isolation(PolySI)', exact: true}).click()
  await page.keyboard.press('Escape')

  const [submission] = await Promise.all([
    postResponse(page, '/run'),
    page.getByRole('button', {name: 'Start', exact: true}).click(),
  ])
  expect(submission.ok()).toBe(true)
  expect(submission.request().postDataJSON()).toMatchObject({
    workload_skipgeneration: true,
    history_type: 'text',
    history_path: 'benchmarks/regression/ser-write-skew/history.txt',
  })
  const {run_uid: uid} = await submission.json()
  await page.waitForURL('**/#/runs')

  const runURL = new URL(`/run/${encodeURIComponent(uid)}`, submission.url()).href
  await expect.poll(async () => {
    const response = await request.get(runURL)
    return response.ok() ? (await response.json())?.status : response.status()
  }, {timeout: 60_000, message: `Wait for built-in fixture run ${uid}`}).toBe('Finished')
  const run = await (await request.get(runURL)).json()
  expect(run.bugs).toHaveLength(1)

  await page.goto(`/#/run_view/${encodeURIComponent(uid)}`)
  await page.getByRole('button', {name: 'Inspect counterexample', exact: true}).click()
  await page.waitForURL('**/#/bug_view/**')
  await expect(page.getByRole('region', {name: 'Dependency graph'}).getByRole('status'))
    .toContainText('Counterexample cycle')
})
