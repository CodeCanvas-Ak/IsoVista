import test from 'node:test'
import assert from 'node:assert/strict'
import {compatibilityWarning, sanitizedOption} from './options.js'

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
