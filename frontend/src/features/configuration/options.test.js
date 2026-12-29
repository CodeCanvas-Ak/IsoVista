import test from 'node:test'
import assert from 'node:assert/strict'
import {DEFAULT_CHECKER_OPTIONS, compatibilityWarning, normalizeCheckerOptions, sanitizedOption} from './options.js'

test('stored options exclude upload references and embedded credentials without mutating the submission', () => {
  const option = {db_password: 'private', db_url: 'jdbc:mysql://user:private@host/db?token=private',
    upload_id: 'id', history_path: '/input'}
  const copy = sanitizedOption(option)
  assert.equal(copy.db_password, '')
  assert.ok(!copy.db_url.includes('private'))
  assert.ok(!('upload_id' in copy || 'history_path' in copy))
  assert.equal(option.db_password, 'private')
})

test('format restrictions include every selected checker', () => {
  const options = [{label: 'PolySER', value: 'POLYSI_SERIALIZABLE'}]
  assert.match(compatibilityWarning('elle', ['SNAPSHOT_ISOLATION', options[0].value], options), /PolySER/)
  assert.equal(compatibilityWarning('text', [options[0].value], options), null)
  assert.match(compatibilityWarning('text', ['ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY'], options), /list-append/)
})

test('catalog entries drive checker options and format checks dynamically', () => {
  const normalized = normalizeCheckerOptions([
    {config: 'CUSTOM_CHECKER', checker: 'Custom', isolation: 'SNAPSHOT_ISOLATION', label: 'Custom SI', formats: ['text']},
  ])
  assert.equal(normalized.length, 1)
  assert.equal(normalized[0].value, 'CUSTOM_CHECKER')
  assert.match(compatibilityWarning('elle', ['CUSTOM_CHECKER'], normalized), /Custom SI.*register/)
  assert.equal(compatibilityWarning('text', ['CUSTOM_CHECKER'], normalized), null)
  assert.deepEqual(normalizeCheckerOptions([]), DEFAULT_CHECKER_OPTIONS)
})
