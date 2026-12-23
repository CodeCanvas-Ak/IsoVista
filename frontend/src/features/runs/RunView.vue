<script setup>
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import {
  GridComponent,
  LegendComponent,
  MarkAreaComponent,
  ToolboxComponent,
  TooltipComponent,
  VisualMapComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import {computed, onMounted, onUnmounted, ref} from "vue";

echarts.use([
  BarChart,
  LineChart,
  GridComponent,
  LegendComponent,
  MarkAreaComponent,
  ToolboxComponent,
  TooltipComponent,
  VisualMapComponent,
  CanvasRenderer,
])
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

let profileTimeChart;
let profileMemoryChart;
let profileStagesChart;
let runTimeCPUChart;
let runTimeMemoryChart;

let profileData = {}

let stageColorMap = {
  'History Collection': {
    'background': 'rgba(137,194,255,0.2)',
    'color': 'rgb(51,122,255)'
  },
  'Verification': {
    'background': 'rgba(255,202,174,0.2)',
    'color': 'rgb(255,106,0)'
  }
}

const getStageColorLine = (stage) => {
  if (stage === 'History Collection') {
    return stageColorMap[stage]['color']
  } else if (stage.includes('Verification')) {
    return stageColorMap['Verification']['color']
  }
}

const getStageColorBackground = (stage) => {
  if (stage === 'History Collection') {
    return stageColorMap[stage]['background']
  } else if (stage.includes('Verification')) {
    return stageColorMap['Verification']['background']
  }
}

function findStageByTimestamp(timestamp) {
  for (let item of runtimeInfoData.stages) {
    if (timestamp >= item.begin_timestamp && timestamp <= item.end_timestamp) {
      return item.stage;
    }
  }
  return 'No stage found';
}

const createProfileCharts = () => {
  const profileTimeChartDom = document.getElementById('profile-time');
  profileTimeChart = echarts.init(profileTimeChartDom);
  let profileTimeOption;

  profileTimeOption = {
    toolbox: {
      feature: {
        magicType: { type: ['line', 'bar'] },
        saveAsImage: {}
      }
    },
    tooltip: {
      trigger: 'axis'
    },
    legend: {
      textStyle: {
        fontSize: 20
      },
      data: profileData.legend
    },
    xAxis: {
      name: 'name' in profileData ? profileData.name : '',
      nameLocation: 'middle',
      type: 'category',
      boundaryGap: false,
      data: profileData.x_axis,
      axisLabel: {
        fontSize: 20,
        color: '#000',
      },
      nameTextStyle: {
        lineHeight: 56,
        "fontSize": 22,
        color: '#000'
      }
    },
    yAxis: {
      name: 'Time(s)',
      type: 'value',
      axisLabel: {
        fontSize: 20,
        color: '#000'
      },
      nameTextStyle: {
        "fontSize": 22,
        color: '#000'
      }
    },
    series: profileData.timeSeries
  };
  profileTimeOption && profileTimeChart.setOption(profileTimeOption);

  const profileMemoryChartDom = document.getElementById('profile-memory');
  profileMemoryChart = echarts.init(profileMemoryChartDom);
  let profileMemoryOption;

  profileMemoryOption = {
    toolbox: {
      feature: {
        magicType: { type: ['line', 'bar'] },
        saveAsImage: {}
      }
    },
    tooltip: {
      trigger: 'axis'
    },
    legend: {
      textStyle: {
        fontSize: 20
      },
      data: profileData.legend
    },
    xAxis: {
      name: profileData.name,
      nameLocation: 'middle',
      type: 'category',
      boundaryGap: false,
      data: profileData.x_axis,
      axisLabel: {
        fontSize: 20,
        color: '#000',
      },
      nameTextStyle: {
        lineHeight: 56,
        "fontSize": 22,
        color: '#000'
      }
    },
    yAxis: {
      name: 'Memory(MB)',
      type: 'value',
      axisLabel: {
        fontSize: 20,
        color: '#000'
      },
      nameTextStyle: {
        "fontSize": 22,
        color: '#000'
      }
    },
    series: profileData.memorySeries
  };
  profileMemoryOption && profileMemoryChart.setOption(profileMemoryOption);

  const profileStagesChartDom = document.getElementById('profile-stages');
  profileStagesChart = echarts.init(profileStagesChartDom);
  let profileStagesOption;

  profileStagesOption = {
    toolbox: {
      feature: {
        saveAsImage: {}
      }
    },
    tooltip: {
      trigger: "item",
      formatter: function (params) {
        return profileData.idxToChecker[params.dataIndex][params.componentIndex] + "<br/>" + params.marker + params.seriesName + ":&nbsp;&nbsp;<b>" + params.data + "</b>"
      }
    },
    legend: {
      textStyle: {
        fontSize: 20
      },
    },
    // grid: {
    //   left: '3%',
    //   right: '4%',
    //   bottom: '3%',
    //   containLabel: true
    // },
    xAxis: {
      name: profileData.name,
      nameLocation: 'middle',
      type: 'category',
      // boundaryGap: false,
      data: profileData.x_axis,
      axisLabel: {
        fontSize: 20,
        color: '#000',
      },
      nameTextStyle: {
        lineHeight: 56,
        "fontSize": 22,
        color: '#000'
      }
    },
    yAxis: {
      name: 'Time(s)',
      type: 'value',
      axisLabel: {
        fontSize: 20,
        color: '#000'
      },
      nameTextStyle: {
        "fontSize": 22,
        color: '#000'
      }
    },
    series: profileData.stageSeries,
  };

  profileStagesOption && profileStagesChart.setOption(profileStagesOption);
}

let runtimeInfoData = {};
const createRuntimeInfoCharts = () => {
  const runtimeCPUChartDom = document.getElementById('runtime-cpu');
  runTimeCPUChart = echarts.init(runtimeCPUChartDom);
  let runtimeCPUCOption;

  runtimeCPUCOption = {
    toolbox: {
      feature: {
        saveAsImage: {}
      }
    },
    tooltip: {
      trigger: 'axis',
      formatter: function (params) {
        return params[0].axisValueLabel + "<br/>" + params[0].marker + findStageByTimestamp(params[0].data[0]) + ":&nbsp;&nbsp;" + params[0].data[1] + "</br>"
      }
    },
    xAxis: {
      type: 'time',
      axisLabel: {
        formatter: '{HH}:{mm}:{ss}',
        fontSize: 20,
        color: '#000',
        rotate: 30
      },
    },
    yAxis: {
      name: 'CPU(%)',
      type: 'value',
      max: 100,
      axisLabel: {
        fontSize: 20,
        color: '#000'
      },
      nameTextStyle: {
        "fontSize": 22,
        color: '#000'
      }
    },
    visualMap: {
      type: "piecewise",
      show: false,
      dimension: 0,
      pieces: runtimeInfoData.pieces
    },
    series: [
      {
        data: runtimeInfoData.cpuUsage,
        type: 'line',
        smooth: true,
        showSymbol: false,
        markArea: {
          data: runtimeInfoData.markAreas
        }
      },
    ]
  };
  runtimeCPUCOption && runTimeCPUChart.setOption(runtimeCPUCOption);

  console.log(runTimeCPUChart)

  const runtimeMemoryChartDom = document.getElementById('runtime-memory');
  runTimeMemoryChart = echarts.init(runtimeMemoryChartDom);
  let runtimeMemoryCOption;

  runtimeMemoryCOption = {
    toolbox: {
      feature: {
        saveAsImage: {}
      }
    },
    tooltip: {
      trigger: 'axis',
      formatter: function (params) {
        return params[0].axisValueLabel + "<br/>" + params[0].marker + findStageByTimestamp(params[0].data[0]) + ":&nbsp;&nbsp;" + params[0].data[1] + "</br>"
      }
    },
    xAxis: {
      // name: runtimeInfoData.name,
      type: 'time',
      axisLabel: {
        formatter: '{HH}:{mm}:{ss}',
        fontSize: 20,
        color: '#000',
        rotate: 30
      },
    },
    yAxis: {
      name: 'Memory(MB)',
      type: 'value',
      axisLabel: {
        fontSize: 20,
        color: '#000'
      },
      nameTextStyle: {
        "fontSize": 22,
        color: '#000'
      }
    },
    visualMap: {
      type: "piecewise",
      show: false,
      dimension: 0,
      pieces: runtimeInfoData.pieces
    },
    series: [
      {
        data: runtimeInfoData.memoryUsage,
        type: 'line',
        smooth: true,
        showSymbol: false,
        markArea: {
          data: runtimeInfoData.markAreas
        }
      }
    ]
  };
  runtimeMemoryCOption && runTimeMemoryChart.setOption(runtimeMemoryCOption);
}

const run = ref(null);
const loadError = ref('');
const presentation = computed(() => run.value ? runStatus(run.value) : null);
let refreshTimer;
let disposed = false;

const handleGetRuntimeInfoRes = (res_info, res_stage) => {
  runtimeInfoData = res_info.data
  runtimeInfoData.stages = res_stage.data ?? []
  runtimeInfoData.cpuUsage = []
  runtimeInfoData.memoryUsage = []
  for (let i = 0; i < runtimeInfoData.x_axis.length; i++) {
    let timestamp = runtimeInfoData.x_axis[i]
    runtimeInfoData.cpuUsage.push([timestamp, runtimeInfoData.cpu[i]])
    runtimeInfoData.memoryUsage.push([timestamp, (runtimeInfoData.memory[i] / 1024 / 1024).toFixed(2)])
  }
  runtimeInfoData.pieces = []
  runtimeInfoData.markAreas = []
  for (let i = 0; i < runtimeInfoData.stages.length; i++) {
    if (i === 0 && runtimeInfoData.stages[i].begin_timestamp > runtimeInfoData.x_axis[0]) {
      runtimeInfoData.stages[i].begin_timestamp = runtimeInfoData.x_axis[0]
    }
    if (runtimeInfoData.stages[i].end_timestamp === 0xffffffff) {
      runtimeInfoData.stages[i].end_timestamp = runtimeInfoData.x_axis[runtimeInfoData.x_axis.length - 1]
    }
    runtimeInfoData.pieces.push({
      min: runtimeInfoData.stages[i].begin_timestamp,
      max: runtimeInfoData.stages[i].end_timestamp,
      label: runtimeInfoData.stages[i].stage,
      color: getStageColorLine(runtimeInfoData.stages[i].stage)
    })
    runtimeInfoData.markAreas.push([{
      itemStyle: {
        color: getStageColorBackground(runtimeInfoData.stages[i].stage)
      },
      xAxis: runtimeInfoData.stages[i].begin_timestamp,
    }, {
      itemStyle: {
        color: getStageColorBackground(runtimeInfoData.stages[i].stage)
      },
      xAxis: runtimeInfoData.stages[i].end_timestamp,
    }])
  }
  console.log(runtimeInfoData)
}

const handleGetProfileRes = (res)=> {
  console.log(res.data)
  if (!res.data.series) {
    return
  }
  for (let data of res.data.series) {
    for (let i = 0; i < res.data.x_axis.length; i++) {
      data.time[i] = (data.time[i] / 1000).toFixed(2)
      data.memory[i] = (data.memory[i] / 1024).toFixed(2)
    }
    for (let field in data.stage_times) {
      // if (data.stage_times[field].every(element => element === 0)) {
      //   delete data.stage_times[field]
      //   continue
      // }
      for (let i = 0; i < res.data.x_axis.length; i++) {
        data.stage_times[field][i] = (data.stage_times[field][i] / 1000.0).toFixed(2)
      }
    }
  }
  profileData = res.data
  profileData.timeSeries = []
  profileData.memorySeries = []
  profileData.stageSeries = []
  profileData.legend = []
  profileData.idxToChecker = {}
  let maxIndex = {}
  for (let i = 0; i < res.data.x_axis.length; i++) {
    profileData.idxToChecker[i] = {}
    maxIndex[i] = 0
  }
  for (let [seriesIdx, series] of profileData.series.entries()) {
    console.log("series")
    console.log(seriesIdx, series)
    profileData.timeSeries.push({
      name: series.checker,
      data: series.time,
      type: 'line'
    })
    profileData.memorySeries.push({
      name: series.checker,
      data: series.memory,
      type: 'line'
    })
    console.log(maxIndex)
    Object.entries(series.stage_times).forEach(([stage, state_times], stageIdx) => {
      profileData.stageSeries.push({
        name: stage,
        type: 'bar',
        stack: series.checker,
        emphasis: {},
        data: state_times,
      })
      for (let [timeIdx, time] of state_times.entries()) {
        profileData.idxToChecker[timeIdx][maxIndex[timeIdx]] = series.checker
        maxIndex[timeIdx] += 1
      }
    })
    console.log(profileData.idxToChecker)

    profileData.legend.push(series.checker)
  }
  console.log(profileData)
}

const setProfileData = ()=> {
  profileTimeChart.setOption({
    series: profileData.timeSeries,
    xAxis: {
      data: profileData.x_axis,
    },
    legend: {
      data: profileData.legend
    },
  })
  profileMemoryChart.setOption({
    series: profileData.memorySeries,
    xAxis: {
      data: profileData.x_axis,
    },
    legend: {
      data: profileData.legend
    },
  })
  profileStagesChart.setOption({
    series: profileData.stageSeries,
    xAxis: {
      data: profileData.x_axis,
    },
  })
}

const setRuntimeData = ()=> {
  runTimeCPUChart.setOption({
    visualMap: {
      pieces: runtimeInfoData.pieces
    },
    series: {
      data: runtimeInfoData.cpuUsage,
      markArea: {
        data: runtimeInfoData.markAreas
      }
    }
  })
  runTimeMemoryChart.setOption({
    visualMap: {
      pieces: runtimeInfoData.pieces
    },
    series: {
      data: runtimeInfoData.memoryUsage,
      markArea: {
        data: runtimeInfoData.markAreas
      }
    }
  })
}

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
    if (info.data?.x_axis) {
      handleGetRuntimeInfoRes(info, stages)
      setRuntimeData()
    }
    if (profile.data?.series) {
      handleGetProfileRes(profile)
      setProfileData()
    }
    if (active) refreshTimer = setTimeout(refresh, 1000)
  } catch {
    if (!disposed) {
      loadError.value = 'Run details could not be loaded.'
      refreshTimer = setTimeout(refresh, 3000)
    }
  }
}

onMounted(() => {
  createProfileCharts()
  createRuntimeInfoCharts()
  refresh()
})

onUnmounted(() => {
  disposed = true
  clearTimeout(refreshTimer)
  const charts = [profileTimeChart, profileMemoryChart, profileStagesChart, runTimeCPUChart, runTimeMemoryChart]
  charts.forEach(chart => {
    if (chart) {
      chart.dispose()
    }
  })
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

.runtime-info-container {
  display: flex;
}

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
