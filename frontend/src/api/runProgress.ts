import type {RunProgressModel, RunStatusResponse} from './openapi-types'

export interface ProgressDisplay {
  stageLabel: string
  percent: number | null
  showBar: boolean
  logTail: string
}

function clampPercent(value: number): number | null {
  if (!Number.isFinite(value)) return null
  return Math.min(100, Math.max(0, value))
}

/** Maps structured /run/{id} (and active /run_list) payloads onto stage + progress + log-tail display. */
export function toProgressDisplay(run: RunStatusResponse | null | undefined, active: boolean): ProgressDisplay {
  const progress: RunProgressModel | null = run?.progress ?? null
  const stage = progress?.stage ? progress.stage : ''
  const stageLabel = active ? (stage || 'Starting') : ''

  let percent: number | null = null
  if (progress) {
    percent = typeof progress.percentage === 'number' ? clampPercent(progress.percentage) : null
  } else if (active && typeof run?.percentage === 'number') {
    percent = clampPercent(run.percentage)
  }

  return {
    stageLabel,
    percent,
    showBar: percent !== null,
    logTail: typeof run?.log_tail === 'string' ? run.log_tail : '',
  }
}
