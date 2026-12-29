<script setup>
import {computed, onMounted, onUnmounted, ref} from 'vue'
import {createRunCharts} from './runCharts.js'
import {
  get_current_profile,
  get_run,
  get_current_runtime_info, get_current_runtime_stage,
  get_run_profile,
  get_runtime_info, get_runtime_stage,
} from "@/api/api.js";
import {checkerDetails, runStatus} from './runStatus.js';

const props = defineProps({
  run_id: {
    type: String,
    required: true
  }
})

let charts
const run = ref(null);
const loadError = ref('');
const presentation = computed(() => run.value ? runStatus(run.value) : null);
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
    const [info, stages, profile] = await Promise.all(active
      ? [get_current_runtime_info(uid), get_current_runtime_stage(uid), get_current_profile(uid)]
      : [get_runtime_info(uid), get_runtime_stage(uid), get_run_profile(uid)])
    if (disposed) return
    if (info.data?.x_axis) charts.updateRuntime(info.data, Array.isArray(stages.data) ? stages.data : [])
    if (profile.data?.series) charts.updateProfile(profile.data)
    if (active) refreshTimer = setTimeout(refresh, 1000)
  } catch {
    if (!disposed) {
      loadError.value = 'Run details could not be loaded.'
      refreshTimer = setTimeout(refresh, 3000)
    }
  }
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
      <template v-if="run">
        <h2>Checker results</h2>
        <el-tag :type="presentation.type">{{ presentation.label }}</el-tag>
        <p v-if="run.error">{{ run.error }}</p>
        <el-table v-if="run.checker_results?.length" :data="run.checker_results">
          <el-table-column prop="checker" label="Checker" />
          <el-table-column prop="isolation" label="Isolation" />
          <el-table-column prop="status" label="Status" width="140" />
          <el-table-column prop="duration_ms" label="Duration (ms)" width="150" />
          <el-table-column label="Details">
            <template #default="{ row }">{{ checkerDetails(row) }}</template>
          </el-table-column>
        </el-table>
      </template>
    </el-main>
    <el-header>
      <span class="info">
        Runtime Info
      </span>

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
