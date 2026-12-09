<script setup>
import {onBeforeUnmount, onMounted, ref, watch} from "vue"
import {ElMessage} from 'element-plus'
import {download_run, get_current_log, get_run_list, stop_run} from "@/api/api.js";
import {saveDownload} from '@/utils/download.js';
import {runStatus} from './runStatus.js';
import { useRouter } from 'vue-router'

const router = useRouter()

const tableData = ref([])

async function get_runs() {
  try {
    const {data} = await get_run_list()
    tableData.value = data.map(run => ({
      id: run.run_id,
      uid: run.run_uid ?? String(run.run_id),
      dbType: run.db_type,
      dbIsolation: run.db_isolation,
      checkerIsolation: run.checker_isolation,
      histCount: run.hist_count,
      bugCount: run.bug_count,
      status: run.status,
      presentation: runStatus(run),
      percentage: Math.round(run.percentage || 0),
      date: run.timestamp,
    }))
  } catch {
    ElMessage.error('Could not refresh the runs list.')
  }
}

function handleView(row) {
  router.push("/run_view/" + encodeURIComponent(row.uid))
}

async function handleDownload(row) {
  try {
    saveDownload(await download_run(row.uid), `run-${row.uid}.zip`)
  } catch {
    ElMessage.error('Could not download this run.')
  }
}

async function handleStop(row) {
  try {
    await stop_run(row.uid)
    await get_runs()
  } catch (error) {
    ElMessage.error(error.response?.data?.detail || 'Could not stop this run.')
  }
}

let intervalRefreshList = null;
onMounted(async () => {
  await get_runs()
  console.log("start refresh list every 3s")
  intervalRefreshList = setInterval(() => {
    get_runs()
  }, 3000)
})

onBeforeUnmount(() => {
  console.log("stop refresh list")
  clearInterval(intervalRefreshList)
})

const formatDate = (timestamp) => {
  return new Date(timestamp).toLocaleDateString(); // 或者使用其他格式化库
}

const dialogVisible = ref(false)
const currentLog = ref('')
const logRunUid = ref(null)

function openLog(row) {
  logRunUid.value = row.uid
  dialogVisible.value = true
}

watch([dialogVisible, logRunUid], ([open, uid], _previous, onCleanup) => {
  if (!open || !uid) return
  currentLog.value = ''
  let disposed = false
  let timer
  onCleanup(() => {
    disposed = true
    clearTimeout(timer)
  })
  async function refreshLog() {
    try {
      const {data} = await get_current_log(uid)
      if (!disposed && data) currentLog.value = data
    } catch {
      if (!disposed && !currentLog.value) currentLog.value = 'Could not load runtime logs.'
    } finally {
      if (!disposed) timer = setTimeout(refreshLog, 500)
    }
  }
  refreshLog()
})

</script>

<template>
  <el-container class="layout-container-demo" style="height: 100%">
    <el-header>
      <span class="info">
        All Runs
      </span>
    </el-header>

    <el-main>
      <el-scrollbar>
        <el-table :data="tableData" row-key="uid"
                  :default-sort="{ prop: 'id', order: 'ascending' }"
                  stripe
        >
          <el-table-column prop="id" label="ID" width="80"/>
          <el-table-column prop="bugCount" label="Bug Count" width="120"/>
          <el-table-column prop="histCount" label="Hist Count" width="120"/>
          <el-table-column prop="dbType" label="DB Type" width="120"/>
          <el-table-column prop="dbIsolation" label="DB Isolation Level" width="300"/>
          <el-table-column prop="checkerIsolation" label="Checker Isolation Level"/>
          <el-table-column prop="date" label="Date" width="200">
            <template #default="{ row }">
              {{ formatDate(row.date) }}
            </template>
          </el-table-column>
          <el-table-column label="Status" width="190">
            <template #default="{ row }">
              <el-progress v-if="row.status === 'Running'" :percentage="row.percentage" />
              <el-tag v-else :type="row.presentation.type">{{ row.presentation.label }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="Operations" width="235">
            <template #default="scope">
              <div style="display: flex;align-items: center">
                <el-button
                    link
                    type="primary"
                    @click="handleView(scope.row)"
                >View</el-button
                >
                <el-button v-if="scope.row.status === 'Running'" link type="primary"
                           @click="openLog(scope.row)">Logs</el-button>
                <el-button
                    v-if="['Running', 'Pending'].includes(scope.row.status)"
                    link
                    type="danger"
                    @click="handleStop(scope.row)"
                >Stop</el-button>
                <el-button v-else-if="['Finished', 'Failed', 'Stopped'].includes(scope.row.status)"
                           link type="primary" @click="handleDownload(scope.row)">Download</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </el-scrollbar>
    </el-main>
    <el-dialog class="current-log" v-model="dialogVisible" title="Runtime logs">
      <pre>{{currentLog}}</pre>
    </el-dialog>
  </el-container>
</template>

<style scoped>
.layout-container-demo .el-header {
  position: relative;
  color: var(--el-text-color-primary);
  margin-bottom: 20px;
}

.layout-container-demo .el-main {
  padding: 0;
}

.layout-container-demo .toolbar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 100%;
  right: 20px;
}

.info {
  font-size: 28px;
  display: inline-block;
  margin-top: 20px;
  font-weight: bold;
  margin-right: 20px;
}

.current-log {
  overflow: auto;
}
.current-log pre {
  white-space: pre-wrap;
  word-wrap: break-word;
}

</style>
