import {test} from 'node:test'
import assert from 'node:assert/strict'
import path from 'node:path'
import fs from 'node:fs'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'
import {toProgressDisplay} from './runProgress.ts'

const require = createRequire(import.meta.url)
const ts = require('typescript')
const here = path.dirname(fileURLToPath(import.meta.url))

test('structured progress drives stage and monotonic percentage bar', () => {
  const display = toProgressDisplay({
    status: 'Running',
    percentage: 5,
    progress: {stage: 'PolySI Verification', percentage: 42.5, completed_units: 17, total_units: 40},
    log_tail: 'tail-line\n',
  }, true)
  assert.deepEqual(display, {
    stageLabel: 'PolySI Verification',
    percent: 42.5,
    showBar: true,
    logTail: 'tail-line\n',
  })
})

test('unknown total shows stage only and clamps invalid percentages', () => {
  const unknownTotal = toProgressDisplay({
    status: 'Running',
    percentage: 99,
    progress: {stage: 'External Checker', percentage: null},
  }, true)
  assert.equal(unknownTotal.stageLabel, 'External Checker')
  assert.equal(unknownTotal.percent, null)
  assert.equal(unknownTotal.showBar, false)

  const over = toProgressDisplay({progress: {stage: 'Archive', percentage: 150}}, false)
  assert.equal(over.percent, 100)
  assert.equal(over.stageLabel, '')
})

test('fallback without progress.json uses run percentage and empty values stay safe', () => {
  assert.deepEqual(toProgressDisplay({percentage: 20, log_tail: '3 of 10'}, true), {
    stageLabel: 'Starting',
    percent: 20,
    showBar: true,
    logTail: '3 of 10',
  })
  assert.deepEqual(toProgressDisplay(null, true), {
    stageLabel: 'Starting',
    percent: null,
    showBar: false,
    logTail: '',
  })
})

test('generated OpenAPI declarations and runProgress.ts pass strict TypeScript check', () => {
  const declarations = path.join(here, 'openapi-types.d.ts')
  const source = path.join(here, 'runProgress.ts')
  const dtsText = fs.readFileSync(declarations, 'utf8')
  assert.match(dtsText, /source-openapi-sha256: [a-f0-9]{64}/)
  assert.match(dtsText, /export interface RunProgressModel \{/)
  assert.match(dtsText, /progress\?: RunProgressModel \| null/)

  const program = ts.createProgram({
    rootNames: [source, declarations],
    options: {
      strict: true,
      noEmit: true,
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.ESNext,
      moduleResolution: ts.ModuleResolutionKind.Bundler,
      skipLibCheck: true,
    },
  })
  const diagnostics = ts.getPreEmitDiagnostics(program)
  const messages = diagnostics.map(d => ts.flattenDiagnosticMessageText(d.messageText, '\n'))
  assert.deepEqual(messages, [], `TypeScript errors: ${messages.join('; ')}`)

  // Negative control: the checker must reject a wrong RunStatusResponse progress stage type.
  const virtualFile = path.join(here, '__virtual_typecheck_probe.ts').replace(/\\/g, '/')
  const virtualSource = `import type {RunStatusResponse} from ${JSON.stringify(declarations.replace(/\\/g, '/'))};\nconst bad: RunStatusResponse = {progress: {stage: 123}};\nexport {bad};\n`
  const host = ts.createCompilerHost({strict: true, noEmit: true, moduleResolution: ts.ModuleResolutionKind.Bundler})
  const origGetSourceFile = host.getSourceFile.bind(host)
  const origFileExists = host.fileExists.bind(host)
  const origReadFile = host.readFile.bind(host)
  host.fileExists = (name) => name === virtualFile || origFileExists(name)
  host.readFile = (name) => name === virtualFile ? virtualSource : origReadFile(name)
  host.getSourceFile = (name, langVersion, onError, shouldCreate) => (
    name === virtualFile
      ? ts.createSourceFile(name, virtualSource, langVersion, true)
      : origGetSourceFile(name, langVersion, onError, shouldCreate)
  )
  const badProgram = ts.createProgram([virtualFile], {strict: true, noEmit: true, skipLibCheck: true, moduleResolution: ts.ModuleResolutionKind.Bundler}, host)
  const codes = ts.getPreEmitDiagnostics(badProgram).map(d => d.code)
  assert.ok(codes.includes(2322), `expected TS2322 for bad stage type, got ${JSON.stringify(codes)}`)
})
