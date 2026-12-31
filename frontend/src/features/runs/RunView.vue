<script setup>
import {computed, onMounted, onUnmounted, ref} from 'vue'
import {useRouter} from 'vue-router'
import {createRunCharts} from './runCharts.js'
import {
  get_current_profile,
  get_run,
  get_current_runtime_info, get_current_runtime_stage,
  get_run_profile, download_diagnostics,
  get_runtime_info, get_runtime_stage,
} from "@/api/api.js";
import {checkerDetails, matchingBugUid, runStatus} from './runStatus.js';
import {toProgressDisplay} from '@/api/runProgress';
import {saveDownload} from '@/utils/download.js';
import {extractErrorMessage} from '@/utils/errorMessage.js';

const router = useRouter()

const props = defineProps({
  run_id: {
    type: String,
    required: true
  }
})

let charts
const run = ref(null);
const loadError = ref('');
const metricWarning = ref('');
const diagnosticsError = ref('');
const presentation = computed(() => run.value ? runStatus(run.value) : null);
const progressDisplay = computed(() => toProgressDisplay(run.value, ['Pending', 'Running', 'Stopping'].includes(run.value?.status)));
let refreshTimer;
let disposed = false;

async function refresh() {
  try {
    const {data} = await get_run(props.run_id)
    if (disposed) return
    run.value = data
    if (!data) {
      loadError.value = 'Run was not found.'
      return
    }
    loadError.value = ''
    const uid = data.run_uid ?? props.run_id
    const active = ['Pending', 'Running', 'Stopping'].includes(data.status)
    const [info, stages, profile] = await Promise.allSettled(active
      ? [get_current_runtime_info(uid), get_current_runtime_stage(uid), get_current_profile(uid)]
      : [get_runtime_info(uid), get_runtime_stage(uid), get_run_profile(uid)])
    if (disposed) return
    const unavailable = []
    if (info.status === 'rejected') unavailable.push('runtime samples')
    if (stages.status === 'rejected') unavailable.push('stage timeline')
    if (profile.status === 'rejected') unavailable.push('checker profiles')
    metricWarning.value = unavailable.length ? 'Unavailable metrics: ' + unavailable.join(', ') : ''
    const samples = info.value?.data
    const events = stages.value?.data
    const measurements = profile.value?.data
    if (samples?.x_axis) charts.updateRuntime(samples, Array.isArray(events) ? events : [])
    if (measurements?.series) charts.updateProfile(measurements)
    if (active) refreshTimer = setTimeout(refresh, 1000)
  } catch {
    if (!disposed) {
      loadError.value = 'Run details could not be loaded.'
      refreshTimer = setTimeout(refresh, 3000)
    }
  }
}

async function handleDiagnostics() {
  const uid = run.value?.run_uid ?? props.run_id
  try {
    saveDownload(await download_diagnostics(uid), `isovista-diagnostics-${uid}.zip`)
  } catch (error) {
    diagnosticsError.value = extractErrorMessage(error, 'Diagnostics bundle could not be downloaded.')
  }
}

function bugUidForRow(row, rowIndex) {
  const checks = run.value?.checker_results || []
  let rejectIndex = 0
  for (let i = 0; i < rowIndex; i++) {
    if (checks[i]?.status === 'reject') rejectIndex++
  }
  return matchingBugUid(row, run.value?.bugs, rejectIndex)
}

function inspectBug(bugUid) {
  router.push('/bug_view/' + encodeURIComponent(bugUid))
}

onMounted(() => {
  charts = createRunCharts()
  refresh()
})

onUnmounted(() => {
  disposed = true
  clearTimeout(refreshTimer)
  charts?.dispose()
})
</script>

<template>
  <el-container>
    <el-main class="checker-results">
      <el-alert v-if="loadError" :title="loadError" type="error" :closable="false" />
      <el-alert v-else-if="metricWarning" :title="metricWarning" type="warning" :closable="false" />
      <el-alert v-if="diagnosticsError" :title="diagnosticsError" type="error" @close="diagnosticsError = ''" />
      <template v-if="run">
        <h2>Checker results</h2>
        <el-tag :type="presentation.type">{{ presentation.label }}</el-tag>
        <div v-if="progressDisplay.stageLabel || progressDisplay.percent != null" class="run-progress-panel">
          <span v-if="progressDisplay.stageLabel">Stage: {{ progressDisplay.stageLabel }}</span>
          <el-progress v-if="progressDisplay.percent != null" :percentage="Math.round(progressDisplay.percent)" />
        </div>
        <pre v-if="progressDisplay.logTail" class="run-log-tail">{{ progressDisplay.logTail }}</pre>
        <p v-if="run.error">{{ run.error }}</p>
        <el-table v-if="run.checker_results?.length" :data="run.checker_results">
          <el-table-column prop="checker" label="Checker" />
          <el-table-column prop="isolation" label="Isolation" />
          <el-table-column prop="status" label="Status" width="140" />
          <el-table-column prop="duration_ms" label="Duration (ms)" width="150" />
          <el-table-column label="Details" min-width="210">
            <template #default="{ row, $index }">
              <span>{{ checkerDetails(row) }}</span>
              <details v-if="Array.isArray(row.assumptions) && row.assumptions.length">
                <summary>Checker assumptions</summary>
                <ul>
                  <li v-for="(assumption, index) in row.assumptions" :key="index">{{ assumption }}</li>
                </ul>
              </details>
              <el-button
                  v-if="bugUidForRow(row, $index)"
                  link
                  type="primary"
                  @click="inspectBug(bugUidForRow(row, $index))"
              >Inspect counterexample</el-button>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-main>
    <el-header>
      <span class="info">
        Runtime Info
      </span>
      <el-button link type="primary" style="margin-left: 16px" @click="handleDiagnostics">Diagnostics</el-button>
    </el-header>
    <el-main class="runtime-info-container">
      <div id="runtime-cpu" class="chart"></div>
      <div id="runtime-memory" class="chart"></div>
    </el-main>
    <el-header>
        <span class="info">
          Statistics
        </span>
    </el-header>
    <el-main class="profile-container">
      <div id="profile-time" class="chart"></div>
      <div id="profile-memory" class="chart"></div>
      <div id="profile-stages" class="chart"></div>
    </el-main>
  </el-container>
</template>

<style scoped>
.checker-results {
  flex: none;
}

.run-progress-panel {
  margin: 12px 0 6px;
  max-width: 520px;
}

.run-log-tail {
  max-height: 180px;
  overflow: auto;
  padding: 8px;
  background: var(--el-fill-color-light);
  font-size: 12px;
  white-space: pre-wrap;
  word-break: break-all;
}

summary {
  cursor: pointer;
  color: var(--el-color-primary);
}

details ul {
  margin: 4px 0;
  padding-left: 18px;
  overflow-wrap: anywhere;
}

.runtime-info-container,
.profile-container {
  display: flex;
}

.chart {
  width: 800px;
  height: 500px;
}

.info {
  font-size: 28px;
  display: inline-block;
  margin-top: 20px;
  font-weight: bold;
}

</style>
