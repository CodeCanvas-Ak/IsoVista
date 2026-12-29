export const DEFAULT_CHECKER_OPTIONS = [
  {label: 'Read Committed', value: 'READ_COMMITTED', formats: ['text', 'elle']},
  {label: 'Repeatable Read', value: 'REPEATABLE_READ', formats: ['text', 'elle']},
  {label: 'Read Atomicity', value: 'READ_ATOMICITY', formats: ['text', 'elle']},
  {label: 'Transactional Causal Consistency', value: 'TRANSACTIONAL_CAUSAL_CONSISTENCY', formats: ['text', 'elle']},
  {label: 'Snapshot Isolation(PolySI)', value: 'SNAPSHOT_ISOLATION', formats: ['text', 'elle']},
  {label: 'Serializable(VeriStrong)', value: 'SERIALIZABLE', formats: ['text', 'elle']},
  {label: 'Serializable(PolySER)', value: 'POLYSI_SERIALIZABLE', formats: ['text']},
  {label: 'Snapshot Isolation(Viper)', value: 'VIPER_SNAPSHOT_ISOLATION', formats: ['text']},
  {label: 'Snapshot Isolation(VeriStrong)', value: 'POLYSI+_SNAPSHOT_ISOLATION', formats: ['text', 'elle']},
  {label: 'Transactional Causal Consistency(Elle)', value: 'ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY', formats: ['elle']},
]

export function normalizeCheckerOptions(entries) {
  if (!Array.isArray(entries) || entries.length === 0) return DEFAULT_CHECKER_OPTIONS
  const normalized = entries
    .filter(entry => entry && typeof entry.config === 'string' && Array.isArray(entry.formats) && entry.formats.length > 0)
    .map(entry => ({
      label: entry.label || entry.short_label || entry.checker || entry.config,
      value: entry.config,
      formats: [...entry.formats],
      checker: entry.checker,
      isolation: entry.isolation,
    }))
  return normalized.length > 0 ? normalized : DEFAULT_CHECKER_OPTIONS
}

export function compatibilityWarning(historyType, selected, options = DEFAULT_CHECKER_OPTIONS) {
  for (const value of selected) {
    const option = options.find(item => item.value === value)
    const formats = Array.isArray(option?.formats) ? option.formats : null
    if (formats) {
      if (!formats.includes(historyType)) {
        const supported = formats.includes('elle') && !formats.includes('text')
          ? 'list-append history'
          : formats.includes('text') && !formats.includes('elle')
            ? 'read-write register history'
            : formats.join(', ') + ' history'
        return `${option.label} can only check ${supported}`
      }
      continue
    }
    if (historyType === 'text' && value === 'ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY') {
      return 'Transactional Causal Consistency(Elle) can only check list-append history'
    }
    if (historyType === 'elle' && ['VIPER_SNAPSHOT_ISOLATION', 'POLYSI_SERIALIZABLE'].includes(value)) {
      return `${option?.label || value} can only check read-write register history`
    }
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
