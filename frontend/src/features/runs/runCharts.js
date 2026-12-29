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

const axisLabel = {fontSize: 20, color: '#000'}
const nameTextStyle = {fontSize: 22, color: '#000'}
const colors = {
  'History Collection': {line: 'rgb(51,122,255)', area: 'rgba(137,194,255,0.2)'},
  Verification: {line: 'rgb(255,106,0)', area: 'rgba(255,202,174,0.2)'},
}

function chart(id, unit, options, max) {
  const instance = echarts.init(document.getElementById(id))
  instance.setOption({
    yAxis: {name: unit, type: 'value', axisLabel, nameTextStyle, max},
    ...options,
  })
  return instance
}

function profileChart(id, unit, stages = false) {
  const feature = {saveAsImage: {}}
  if (!stages) feature.magicType = {type: ['line', 'bar']}
  return chart(id, unit, {
    toolbox: {feature},
    tooltip: {trigger: stages ? 'item' : 'axis'},
    legend: {textStyle: {fontSize: 20}},
    xAxis: {
      type: 'category', nameLocation: 'middle', boundaryGap: stages, axisLabel,
      nameTextStyle: {...nameTextStyle, lineHeight: 56},
    },
  })
}

function runtimeChart(id, unit, max) {
  return chart(id, unit, {
    xAxis: {type: 'time', axisLabel: {...axisLabel, formatter: '{HH}:{mm}:{ss}', rotate: 30}},
    toolbox: {feature: {saveAsImage: {}}},
    visualMap: {type: 'piecewise', show: false, dimension: 0, pieces: []},
    series: [{type: 'line', smooth: true, showSymbol: false, data: []}],
  }, max)
}

export function createRunCharts() {
  const time = profileChart('profile-time', 'Time(s)')
  const memory = profileChart('profile-memory', 'Memory(MB)')
  const stages = profileChart('profile-stages', 'Time(s)', true)
  const cpu = runtimeChart('runtime-cpu', 'CPU(%)', 100)
  const runtimeMemory = runtimeChart('runtime-memory', 'Memory(MB)')

  function updateProfile({name, x_axis, series}) {
    const xAxis = {name, data: x_axis}
    const legend = {data: series.map(item => item.checker)}
    const lines = (field, divisor) => series.map((item, index) => ({
      id: JSON.stringify([item.checker, index]), name: item.checker, type: 'line', data: item[field].map(value => value == null ? null : (value / divisor).toFixed(2)),
    }))
    const bars = series.flatMap(({checker, stage_times}, index) =>
      Object.entries(stage_times).map(([stage, values]) => ({
        id: JSON.stringify([checker, index, stage]), name: stage, stack: checker, type: 'bar',
        data: values.map(ms => ms == null ? null : (ms / 1000).toFixed(2)),
        tooltip: {
          formatter: ({marker, data}) =>
            echarts.format.encodeHTML(checker) + '<br/>' + marker + echarts.format.encodeHTML(stage) + ': <b>' + data + '</b>',
        },
      })))
    const options = {replaceMerge: ['series']}
    time.setOption({xAxis, legend, series: lines('time', 1000)}, options)
    memory.setOption({xAxis, legend, series: lines('memory', 1024)}, options)
    stages.setOption({xAxis, series: bars}, options)
  }

  function updateRuntime({x_axis, cpu: usage, memory: bytes}, events) {
    const pieces = []
    const areas = []
    for (const [index, event] of events.entries()) {
      const {stage, begin_timestamp, end_timestamp} = event
      const min = index === 0 && begin_timestamp > x_axis[0] ? x_axis[0] : begin_timestamp
      const max = end_timestamp === 0xffffffff ? x_axis.at(-1) : end_timestamp
      const color = stage.includes('Verification') ? colors.Verification : colors[stage]
      pieces.push({min, max, label: stage, color: color?.line})
      areas.push([{xAxis: min, itemStyle: {color: color?.area}}, {xAxis: max}])
    }
    const tooltip = {
      trigger: 'axis',
      formatter: ([{axisValueLabel, marker, data: [timestamp, value]}]) => {
        const piece = pieces.find(({min, max}) => min <= timestamp && timestamp <= max)
        return axisValueLabel + '<br/>' + marker + echarts.format.encodeHTML(piece?.label ?? 'No stage found') + ': ' + value
      },
    }
    const update = (instance, data) => instance.setOption({
      tooltip, visualMap: {pieces}, series: [{data, markArea: {data: areas}}],
    })
    update(cpu, x_axis.map((timestamp, i) => [timestamp, usage[i]]))
    update(runtimeMemory, x_axis.map((timestamp, i) => [timestamp, (bytes[i] / 1024 / 1024).toFixed(2)]))
  }

  return {
    updateProfile,
    updateRuntime,
    dispose() {
      for (const instance of [time, memory, stages, cpu, runtimeMemory]) instance.dispose()
    },
  }
}
