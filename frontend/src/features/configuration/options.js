export function compatibilityWarning(historyType, selected, options) {
  if (historyType === 'text' && selected.includes('ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY')) {
    return 'Transactional Causal Consistency(Elle) can only check list-append history'
  }
  const registerOnly = options.find(({value}) =>
    ['VIPER_SNAPSHOT_ISOLATION', 'POLYSI_SERIALIZABLE'].includes(value) && selected.includes(value))
  if (historyType === 'elle' && registerOnly) {
    return registerOnly.label + ' can only check read-write register history'
  }
  return null
}

export function sanitizedOption(option) {
  const copy = JSON.parse(JSON.stringify(option))
  copy.db_password = ''
  copy.db_url = (copy.db_url || '')
      .replace(/(\/\/[^\s/:@]+:)[^\s/@]+@/g, '$1<redacted>@')
      .replace(/([?;&](?:password|pwd|pass|token|access_token|secret)=)[^&#;]*/gi, '$1<redacted>')
  delete copy.history_path
  delete copy.upload_id
  return copy
}
