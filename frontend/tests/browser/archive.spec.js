import {readFile} from 'node:fs/promises'
import {expect, test} from '@playwright/test'

const runUid = 'run_browser'
const bugUid = `${runUid}:bug_0`
const invalidUid = `${runUid}:bug_1`
const isolation = 'SNAPSHOT_ISOLATION'

function graphArchive(uid, fields) {
  return {
    schema_version: 1,
    name: 'Bug',
    nodes: [],
    edges: [],
    warnings: [],
    counterexample: {format: 'dot', ref: 'conflict.dot'},
    context: {checker: 'PolySI', isolation, run_uid: runUid, bug_uid: uid},
    ...fields,
  }
}

async function stubArchive(page, responses, files = {}) {
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('console', message => {
    if (message.type() === 'error') errors.push(message.text())
  })

  await page.route('**/*', async route => {
    const request = route.request()
    if (!['xhr', 'fetch'].includes(request.resourceType())) return route.continue()

    const path = decodeURIComponent(new URL(request.url()).pathname)
    const headers = {'Access-Control-Allow-Origin': '*'}
    if (request.method() === 'GET') {
      if (Object.hasOwn(responses, path)) return route.fulfill({headers, json: responses[path]})
      if (Object.hasOwn(files, path)) {
        return route.fulfill({headers, body: files[path], contentType: 'text/vnd.graphviz'})
      }
    }
    errors.push(`Unexpected archive request: ${request.method()} ${path}`)
    return route.abort()
  })
  return errors
}

async function expectPainted(canvas) {
  await expect(canvas).toBeVisible()
  await expect.poll(() => canvas.evaluate(source => {
    const sample = document.createElement('canvas')
    sample.width = sample.height = 32
    const context = sample.getContext('2d')
    context.drawImage(source, 0, 0, sample.width, sample.height)
    const {data} = context.getImageData(0, 0, sample.width, sample.height)
    return data.some((channel, index) => channel !== data[index % 4])
  }), {message: 'The canvas should contain painted content'}).toBe(true)
}

test('logs and stop use the selected UID and a pending stop keeps downloads hidden', async ({page}) => {
  const target = {run_uid: runUid, run_id: 2, db_type: 'H2', status: 'Running'}
  const errors = await stubArchive(page, {
    '/run_list': [{run_uid: 'run_other', run_id: 1, db_type: 'MYSQL', status: 'Running'}, target],
  })
  const headers = {'Access-Control-Allow-Origin': '*'}
  const stops = []
  await page.route('**/current_log*', route => {
    const uid = new URL(route.request().url()).searchParams.get('run')
    return route.fulfill({headers, json: 'Logs for ' + uid})
  })
  await page.route('**/stop*', route => {
    const request = route.request()
    stops.push([request.method(), new URL(request.url()).searchParams.get('run')])
    target.status = 'Stopping'
    return route.fulfill({headers, json: {message: 'Stop requested', run_uid: runUid}})
  })

  await page.goto('/#/runs')
  const row = page.getByRole('row').filter({hasText: 'H2'})
  await row.getByRole('button', {name: 'Logs'}).click()
  await expect(page.getByRole('dialog')).toContainText('Logs for ' + runUid)
  await page.keyboard.press('Escape')
  await row.getByRole('button', {name: 'Stop'}).click()
  await expect(row).toContainText('Stopping')
  await expect(row.getByRole('button', {name: /Stop|Download/})).toHaveCount(0)
  expect(stops).toEqual([['PUT', runUid]])
  expect(errors).toEqual([])
})

test('archived runtime charts survive an unavailable checker profile', async ({page}) => {
  await stubArchive(page, {
    [`/run/${runUid}`]: {run_uid: runUid, status: 'Finished', bug_count: 0},
    [`/runtime_info/${runUid}`]: {x_axis: [100, 200], cpu: [5, 10], memory: [1048576, 2097152]},
    [`/runtime_stage/${runUid}`]: [],
  })
  await page.route(`**/run_profile/${runUid}`, route => route.fulfill({
    status: 500, headers: {'Access-Control-Allow-Origin': '*'}, body: 'Unavailable',
  }))
  await page.goto(`/#/run_view/${runUid}`)
  await expect(page.getByText('Unavailable metrics: checker profiles')).toBeVisible()
  await expectPainted(page.locator('#runtime-cpu canvas').first())
  await expectPainted(page.locator('#runtime-memory canvas').first())
  await expect(page.getByText('Run details could not be loaded.')).toHaveCount(0)
})

test('the third rejection opens bug_2 even when bug_10 sorts before it', async ({page}) => {
  const check = {checker: 'PolySI', isolation, status: 'reject', counterexample_ref: 'conflict.dot'}
  const uid = runUid + ':bug_2'
  await stubArchive(page, {
    [`/run/${runUid}`]: {
      run_uid: runUid, status: 'Finished', bug_count: 11,
      checker_results: [check, {...check, status: 'accept'}, ...Array(10).fill(check)],
      bugs: [0, 1, 10, 2].map(n => ({checker: 'PolySI', isolation, bug_uid: runUid + ':bug_' + n})),
    },
    [`/runtime_info/${runUid}`]: null,
    [`/runtime_stage/${runUid}`]: null,
    [`/run_profile/${runUid}`]: null,
    [`/view/${uid}`]: graphArchive(uid, {}),
  })
  await page.goto(`/#/run_view/${runUid}`)
  const links = page.getByRole('button', {name: 'Inspect counterexample'})
  await expect(links).toHaveCount(4)
  await links.nth(2).click()
  await expect(page).toHaveURL(url => decodeURIComponent(url.hash) === '#/bug_view/' + uid)
})

test('archived checker results and counterexample graph render in one session', async ({page}) => {
  const errors = await stubArchive(page, {
    [`/run/${runUid}`]: {
      run_uid: runUid,
      status: 'Finished',
      bug_count: 1,
      checker_results: [
        {checker: 'PolySI', isolation, status: 'reject', duration_ms: 14, counterexample_ref: 'conflict.dot'},
        {checker: 'BalanceSnapshot', isolation: 'BALANCE_SNAPSHOT_ISOLATION', status: 'accept', duration_ms: 3,
          assumptions: ['Fixed named accounts, Balance reads around one committed Amalgamate']},
      ],
      bugs: [{bug_uid: bugUid, checker: 'PolySI', isolation}],
    },
    [`/runtime_info/${runUid}`]: {x_axis: [100, 200], cpu: [5, 10], memory: [1048576, 2097152]},
    [`/runtime_stage/${runUid}`]: [
      {stage: 'History Collection', begin_timestamp: 100, end_timestamp: 150},
      {stage: 'Verification', begin_timestamp: 150, end_timestamp: 0xffffffff},
    ],
    [`/run_profile/${runUid}`]: {
      name: 'transactions', x_axis: [3], series: [
        {checker: 'PolySI', time: [14], memory: [1024], stage_times: {Verify: [12]}},
      ],
    },
    '/bug_list': [{
      bug_id: 1, bug_uid: bugUid, checker_isolation: isolation, db_type: 'H2',
      db_isolation: 'REPEATABLE_READ', timestamp: 1765324800000,
    }],
    [`/view/${bugUid}`]: graphArchive(bugUid, {
      nodes: [
        {id: 't1', label: 'T1', in_cycle: true, ops: 'w(x, 1)', relate_to: []},
        {id: 't2', label: 'T2', in_cycle: true, relate_to: []},
        {id: 't3', label: 'T3', in_cycle: false, relate_to: []},
      ],
      edges: [
        {id: 'e1', source: 't1', target: 't2', label: 'WR(x)', style: 'solid', in_cycle: true, relate_to: []},
        {id: 'e2', source: 't2', target: 't1', label: 'RW(y)', style: 'solid', in_cycle: true, relate_to: []},
        {id: 'e3', source: 't2', target: 't3', label: 'WW(z)', style: 'dotted', in_cycle: false, relate_to: ['e1']},
      ],
    }),
  })

  await Promise.all([
    ...['runtime_info', 'runtime_stage', 'run_profile'].map(endpoint => page.waitForResponse(
      response => new URL(response.url()).pathname === `/${endpoint}/${runUid}` && response.ok(),
    )),
    page.goto(`/#/run_view/${runUid}`),
  ])
  await expect(page.getByRole('heading', {name: 'Checker results'})).toBeVisible()
  await expect(page.getByText('Violations found', {exact: true})).toBeVisible()
  await expect(page.getByRole('row').filter({hasText: 'PolySI'})).toContainText('reject')
  const assumptions = page.getByText('Checker assumptions', {exact: true})
  await expect(assumptions).toHaveCount(1)
  const condition = page.getByRole('row').filter({hasText: 'BalanceSnapshot'}).getByRole('listitem')
  await expect(condition).toBeHidden()
  await assumptions.click()
  await expect(condition).toBeVisible()
  await expect(condition).toHaveText('Fixed named accounts, Balance reads around one committed Amalgamate')
  for (const chart of ['runtime-cpu', 'runtime-memory', 'profile-time', 'profile-memory', 'profile-stages']) {
    await expectPainted(page.locator(`#${chart} canvas`).first())
  }
  await expect(page.getByRole('alert')).toHaveCount(0)

  await page.getByRole('button', {name: 'Inspect counterexample', exact: true}).click()
  const graph = page.getByRole('region', {name: 'Dependency graph'})
  const status = graph.getByRole('status')
  await expectPainted(graph.locator('canvas'))
  await expect(status).toHaveText(/Counterexample cycle.*2 of 3 transactions.*2 of 3 dependencies/)
  await page.getByRole('menuitem', {name: 'Bugs', exact: true}).click()
  await page.getByRole('button', {name: 'View', exact: true}).click()
  await expectPainted(graph.locator('canvas'))
  await page.getByLabel('Inspect transaction or dependency').selectOption('node:t1')
  await expect(page.getByLabel('Graph item details')).toContainText('w(x, 1)')
  await graph.getByRole('button', {name: 'View full graph'}).click()
  await expect(status).toHaveText(/Full graph.*3 of 3 transactions.*3 of 3 dependencies/)
  await graph.getByRole('button', {name: 'Focus cycle'}).click()
  await expect(status).toContainText('2 of 3 transactions')
  await expect(graph.getByRole('button', {name: 'View full graph'})).toBeEnabled()
  await expect(page.getByRole('alert')).toHaveCount(0)
  expect(errors).toEqual([])
})

test('an unparseable graph still offers the exact original DOT', async ({page}) => {
  const original = 'digraph { invalid -> }\n'
  const message = 'Conflict graph could not be parsed. Download the original DOT for inspection.'
  const errors = await stubArchive(page, {
    [`/view/${invalidUid}`]: graphArchive(invalidUid, {message}),
  }, {[`/download_dot/${invalidUid}`]: original})

  await page.goto(`/#/bug_view/${encodeURIComponent(invalidUid)}`)
  await expect(page.getByRole('status')).toHaveText(message)
  await expect(page.getByRole('region', {name: 'Dependency graph'})).toHaveCount(0)
  const downloadEvent = page.waitForEvent('download')
  await page.getByRole('button', {name: 'Original DOT'}).click()
  const download = await downloadEvent
  expect(await download.failure()).toBeNull()
  expect(download.suggestedFilename()).toBe(`bug-${runUid}_bug_1.dot`)
  expect(await readFile(await download.path())).toEqual(Buffer.from(original))
  expect(errors).toEqual([])
})

test('configuration loads shared checker catalog and submits a built-in fixture', async ({page}) => {
  const submitted = []
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  page.on('console', message => {
    if (message.type() === 'error') errors.push(message.text())
  })
  await page.route('**/*', async route => {
    const request = route.request()
    if (!['xhr', 'fetch'].includes(request.resourceType())) return route.continue()
    const path = decodeURIComponent(new URL(request.url()).pathname)
    const headers = {'Access-Control-Allow-Origin': '*'}
    if (request.method() === 'GET' && path === '/checkers') {
      return route.fulfill({headers, json: [
        {config: 'SNAPSHOT_ISOLATION', checker: 'PolySI', isolation: 'SNAPSHOT_ISOLATION',
         label: 'Snapshot Isolation(PolySI)', formats: ['text', 'elle'], counterexamples: ['dot']},
        {config: 'POLYSI_SERIALIZABLE', checker: 'PolySER', isolation: 'SERIALIZABLE',
         label: 'Serializable(PolySER)', formats: ['text'], counterexamples: ['dot']},
      ]})
    }
    if (request.method() === 'GET' && path === '/packaged_histories') {
      return route.fulfill({headers, json: [
        {path: 'examples/histories/dgraph_si.txt', name: 'dgraph_si.txt', history_type: 'text', group: 'examples'},
      ]})
    }
    if (request.method() === 'GET' && path === '/run_list') {
      return route.fulfill({headers, json: []})
    }
    if (request.method() === 'POST' && path === '/run') {
      submitted.push(request.postDataJSON())
      return route.fulfill({headers, json: {run_uid: 'run_fixture'}})
    }
    errors.push(`Unexpected request: ${request.method()} ${path}`)
    return route.abort()
  })

  await page.goto('/#/configuration')
  await page.getByPlaceholder('JDBC URL').fill('jdbc:mysql://host/db?token=fixture-secret')
  await page.getByPlaceholder('DB password').fill('fixture-secret')
  await page.locator('.el-carousel__arrow--right').click()
  await page.locator('.el-switch').filter({hasText: 'Skip Generator'}).click()
  await page.getByRole('button', {name: 'Built-in fixture', exact: true}).click()
  await page.locator('.el-form-item').filter({hasText: 'Fixture'}).locator('.el-select').click()
  await page.getByRole('option', {name: 'examples: dgraph_si.txt', exact: true}).click()
  await page.locator('.el-carousel__arrow--right').click()
  await page.getByPlaceholder('0 (no limit)').fill('5000')
  await page.getByRole('button', {name: 'Start', exact: true}).click()
  await page.waitForURL('**/#/runs')
  expect(submitted).toHaveLength(1)
  expect(submitted[0]).toMatchObject({
    workload_skipgeneration: true,
    history_type: 'text',
    history_path: 'examples/histories/dgraph_si.txt',
    checker_timeout_ms: 5000,
  })
  expect(submitted[0].upload_id).toBeUndefined()
  const saved = await page.evaluate(() => JSON.parse(localStorage.getItem('savedOptions')))
  expect(saved).toHaveLength(1)
  expect(JSON.stringify(saved)).not.toContain('fixture-secret')
  expect(saved[0]).not.toHaveProperty('history_path')
  expect(errors).toEqual([])
})
