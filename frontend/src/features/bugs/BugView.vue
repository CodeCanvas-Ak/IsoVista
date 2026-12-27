<script setup>
import {computed, nextTick, onMounted, onUnmounted, ref, shallowRef} from 'vue'
import {Arrow, Graph, Util} from '@antv/g6'
import {download_bug, download_dot, get_graph} from '@/api/api'
import {saveDownload} from '@/utils/download.js'
import {graphTikz, visibleGraph} from './graphPresentation.js'

const props = defineProps({bug_id: {type: String, required: true}})

const dependencyTypes = [
  {code: 'WR', text: 'Write → read', color: '#1d59b8'},
  {code: 'WW', text: 'Write → write', color: '#9e4e16'},
  {code: 'RW', text: 'Read → write', color: '#8d3481'},
  {code: 'SO', text: 'Session order', color: '#21715f'},
]

const artifact = shallowRef(null)
const canvas = ref(null)
const selectedKey = ref('')
const showFull = ref(false)
const previewEnabled = ref(false)
const expandedEdges = shallowRef(new Set())
const loadError = ref('')
const downloadError = ref('')
const renderError = ref('')
const loading = ref(true)
const layoutPending = ref(false)
let graph
let resizeObserver
let layoutType
let fitAfterLayout = false
let disposed = false

const hasCycle = computed(() => artifact.value?.edges.some(edge => edge.in_cycle))
const preview = computed(() => artifact.value
  ? visibleGraph(artifact.value, showFull.value || !hasCycle.value, expandedEdges.value)
  : {nodes: [], edges: []})
const largePreview = computed(() => useGrid(preview.value))
const hideCanvas = computed(() => largePreview.value && !hasCycle.value && !previewEnabled.value)
const hasPreview = computed(() => preview.value.nodes.length > 0)
const selectedNode = computed(() => preview.value.nodes.find(node => nodeKey(node.id) === selectedKey.value))
const selectedEdge = computed(() => preview.value.edges.find(edge => edgeKey(edge.id) === selectedKey.value))
const nodeById = computed(() => new Map(artifact.value?.nodes.map(node => [node.id, node])))
const edgeById = computed(() => new Map(artifact.value?.edges.map(edge => [edge.id, edge])))
const parentIds = computed(() => selectedEdge.value?.relate_to ?? selectedNode.value?.relate_to ?? [])
const expanded = computed(() => expandedEdges.value.has(selectedEdge.value?.id))
const supportsExpansion = computed(() => {
  const id = selectedEdge.value?.id
  return id && [...artifact.value.nodes, ...artifact.value.edges].some(item => item.relate_to.includes(id))
})

const source = computed(() => {
  const context = artifact.value?.context
  return [context?.checker, context?.isolation, context?.run_uid, context?.bug_uid ?? props.bug_id].filter(Boolean)
})

function useGrid(data) {
  return data.nodes.length > 100 || data.edges.length > 250
}

function nodeKey(id) {
  return 'node:' + id
}

function edgeKey(id) {
  return 'edge:' + id
}

function transactionLabel(id) {
  return nodeById.value.get(id)?.label ?? id
}

function edgeDescription(edge) {
  return transactionLabel(edge.source) + ' → ' + transactionLabel(edge.target) + ' · ' + (edge.label || 'Unlabeled')
}

function graphModels(view, keepPositions) {
  const nodes = view.nodes.map(node => {
    const id = nodeKey(node.id)
    const position = keepPositions ? graph.findById(id)?.getModel() : null
    return {
      id,
      label: node.label,
      inCycle: node.in_cycle,
      x: position?.x,
      y: position?.y,
      fx: position?.x ?? null,
      fy: position?.y ?? null,
      style: {
        fill: node.in_cycle ? '#e9f1ff' : '#f6f8fb',
        stroke: node.in_cycle ? '#2659a4' : '#929eb0',
        lineWidth: node.in_cycle ? 2 : 1,
      },
    }
  })

  const groups = new Map()
  const edges = view.edges.map(edge => {
    const color = dependencyTypes.find(({code}) => edge.label.split(/\s+/).some(
      part => part === code || part.startsWith(code + '('),
    ))?.color ?? '#54657a'
    const model = {
      id: edgeKey(edge.id),
      source: nodeKey(edge.source),
      target: nodeKey(edge.target),
      label: edge.label.length > 38 ? edge.label.slice(0, 37) + '…' : edge.label,
      fullLabel: edge.label,
      // Keep labels off the arrows in compact two-transaction witnesses.
      labelCfg: {refY: view.nodes.length === 2 ? 10 : 0},
      lineStyle: edge.style,
      style: {
        stroke: color,
        lineWidth: edge.in_cycle ? 2.5 : 1.5,
        lineDash: edge.style === 'dotted' ? [2, 5] : edge.style === 'dashed' ? [8, 5] : [],
        endArrow: {path: Arrow.triangle(8, 9, 0), fill: color},
      },
    }
    const pair = JSON.stringify([model.source, model.target].sort())
    if (!groups.has(pair)) groups.set(pair, [])
    groups.get(pair).push(model)
    return model
  })
  for (const parallels of groups.values()) Util.processParallelEdges(parallels, 22, 'quadratic', 'line', 'loop')
  return {nodes, edges}
}

function layoutOptions(type, count) {
  if (type === 'grid') {
    const side = Math.ceil(Math.sqrt(count)) * 140
    return {type, width: side, height: side, preventOverlap: true}
  }
  return {type, preventOverlap: true, linkDistance: count === 2 ? 255 : 150, maxIteration: 150, animate: false}
}

function selectItem(key) {
  const previous = graph?.findById(selectedKey.value)
  if (previous) graph.setItemState(previous, 'selected', false)
  selectedKey.value = key
  const item = graph?.findById(key)
  if (item) graph.setItemState(item, 'selected', true)
}

async function renderPreview({fit = false, keepPositions = false} = {}) {
  await nextTick()
  if (disposed || !canvas.value || hideCanvas.value || !hasPreview.value) return

  renderError.value = ''
  try {
    updatePreview(fit, keepPositions)
  } catch (error) {
    console.error('Could not render the counterexample graph', error)
    resizeObserver?.disconnect()
    graph?.destroy()
    graph = undefined
    layoutPending.value = false
    renderError.value = 'The graph preview could not be rendered. The original artifact is available to download.'
  }
}

function updatePreview(fit, keepPositions) {
  const view = preview.value
  const type = useGrid(view) ? 'grid' : 'force2'
  const options = layoutOptions(type, view.nodes.length)
  const models = graphModels(view, keepPositions && type === 'force2')
  layoutPending.value = true
  fitAfterLayout = fit || !graph
  if (!graph) {
    graph = new Graph({
      container: canvas.value,
      width: canvas.value.clientWidth,
      height: canvas.value.clientHeight,
      layout: options,
      modes: {default: ['drag-canvas', 'zoom-canvas', 'drag-node']},
      defaultNode: {type: 'rect', size: [116, 36], style: {radius: 7, cursor: 'pointer'}},
      defaultEdge: {
        style: {cursor: 'pointer', lineAppendWidth: 8},
        labelCfg: {autoRotate: true, style: {fontSize: 11, background: {fill: '#fff', padding: [2, 3]}}},
      },
      nodeStateStyles: {selected: {stroke: '#124ead', lineWidth: 3}},
      edgeStateStyles: {selected: {lineWidth: 5}},
    })
    graph.on('node:click', ({item}) => selectItem(item.getID()))
    graph.on('edge:click', ({item}) => selectItem(item.getID()))
    graph.on('canvas:click', () => selectItem(''))
    graph.on('afterlayout', () => {
      if (fitAfterLayout) graph.fitView(36)
      layoutPending.value = false
    })
    resizeObserver = new ResizeObserver(() => {
      const width = canvas.value?.clientWidth
      const height = canvas.value?.clientHeight
      if (width && height) graph.changeSize(width, height)
    })
    resizeObserver.observe(canvas.value)
    graph.read(models)
  } else {
    if (layoutType !== type || type === 'grid' || graph.getNodes().length !== view.nodes.length) {
      graph.updateLayout({...options, disableTriggerLayout: true})
    }
    graph.changeData(models, false)
  }
  layoutType = type
  selectItem(graph.findById(selectedKey.value) ? selectedKey.value : '')
}

function toggleFullGraph() {
  showFull.value = !showFull.value
  renderPreview({fit: true})
}

function enablePreview() {
  previewEnabled.value = true
  renderPreview()
}

function toggleDerivation() {
  const id = selectedEdge.value.id
  const updated = new Set(expandedEdges.value)
  if (expanded.value) {
    updated.delete(id)
    const remaining = visibleGraph(artifact.value, false, updated)
    const visibleIds = new Set(remaining.edges.map(edge => edge.id))
    for (const expandedId of updated) {
      if (!visibleIds.has(expandedId)) updated.delete(expandedId)
    }
  } else {
    updated.add(id)
  }
  expandedEdges.value = updated
  renderPreview({keepPositions: true})
}

function exportInformation() {
  const range = showFull.value || !hasCycle.value ? 'full-graph' : 'cycle-view'
  const generated = new Date().toISOString()
  const filename = [...source.value, range, generated].join('-').replace(/[^a-zA-Z0-9._-]/g, '_')
  return {filename, caption: [...source.value, range, generated].join(' · ')}
}

function exportPng() {
  if (!graph) return
  graph.downloadFullImage(exportInformation().filename, 'image/png', {backgroundColor: '#fff', padding: 24})
}

function exportTikz() {
  if (!graph) return
  const {filename, caption} = exportInformation()
  const nodes = graph.getNodes().map(item => item.getModel())
  const edges = graph.getEdges().map(item => item.getModel())
  const data = new Blob([graphTikz(nodes, edges, caption)], {type: 'text/plain;charset=utf-8'})
  saveDownload({data}, filename + '.tex')
}

async function downloadArtifact(format) {
  downloadError.value = ''
  try {
    const getFile = format === 'dot' ? download_dot : download_bug
    const response = await getFile(props.bug_id)
    saveDownload(response, 'bug-' + props.bug_id.replace(/[^a-zA-Z0-9._-]/g, '_') + '.' + format)
  } catch {
    downloadError.value = format === 'dot' ? 'The original DOT could not be downloaded.' : 'The bug archive could not be downloaded.'
  }
}

onMounted(async () => {
  try {
    const {data} = await get_graph(props.bug_id)
    if (disposed) return
    if (data.schema_version !== 1) {
      loadError.value = 'This graph uses an unsupported schema version.'
      return
    }
    artifact.value = data
    await renderPreview()
  } catch (error) {
    if (!disposed) loadError.value = error.response?.status === 404
      ? 'This counterexample could not be found.'
      : 'The counterexample graph could not be loaded.'
  } finally {
    if (!disposed) loading.value = false
  }
})

onUnmounted(() => {
  disposed = true
  resizeObserver?.disconnect()
  graph?.destroy()
})
</script>

<template>
  <main class="counterexample">
    <header class="heading">
      <div>
        <h2>{{ artifact?.name || 'Counterexample' }}</h2>
        <p v-if="artifact?.context">{{ source.join(' · ') }}</p>
      </div>
      <div class="actions">
        <el-button v-if="artifact?.counterexample?.format === 'dot'" @click="downloadArtifact('dot')">Original DOT</el-button>
        <el-button @click="downloadArtifact('zip')">Bug archive</el-button>
        <template v-if="hasPreview && !hideCanvas">
          <el-button :disabled="loading || layoutPending || !!renderError" @click="exportPng">Export PNG</el-button>
          <el-button :disabled="loading || layoutPending || !!renderError" @click="exportTikz">Export TikZ</el-button>
        </template>
      </div>
    </header>

    <p v-if="loading" role="status">Loading counterexample…</p>
    <p v-if="loadError" class="notice error" role="alert">{{ loadError }}</p>
    <p v-if="renderError" class="notice error" role="alert">{{ renderError }}</p>
    <p v-if="downloadError" class="notice error" role="alert">{{ downloadError }}</p>
    <p v-if="artifact?.message" class="notice" role="status">{{ artifact.message }}</p>
    <details v-if="artifact?.warnings.length" class="notice" open>
      <summary>Graph warnings ({{ artifact.warnings.length }})</summary>
      <ul><li v-for="warning in artifact.warnings" :key="warning">{{ warning }}</li></ul>
    </details>

    <section v-if="hasPreview" aria-label="Dependency graph">
      <div v-if="hideCanvas" class="notice">
        <p>The archive contains {{ preview.nodes.length }} transactions and {{ preview.edges.length }} dependencies. Open the full graph to preview it in a grid.</p>
        <el-button @click="enablePreview">Render full graph</el-button>
      </div>
      <template v-else>
        <div class="graph-toolbar">
          <div role="status">
            {{ showFull || !hasCycle ? 'Full graph' : 'Counterexample cycle' }}
            · {{ preview.nodes.length }} of {{ artifact.nodes.length }} transactions
            · {{ preview.edges.length }} of {{ artifact.edges.length }} dependencies
          </div>
          <div class="actions">
            <el-button v-if="hasCycle" :disabled="layoutPending" @click="toggleFullGraph">
              {{ showFull ? 'Focus cycle' : 'View full graph' }}
            </el-button>
            <el-button :disabled="layoutPending" @click="graph?.fitView(36)">Fit graph</el-button>
          </div>
        </div>
        <ul class="legend" aria-label="Dependency types">
          <li v-for="type in dependencyTypes" :key="type.code">
            <span class="line" :style="{borderColor: type.color}"></span><strong>{{ type.code }}</strong> {{ type.text }}
          </li>
          <li><span class="line"></span>Solid dependency</li>
          <li><span class="line dotted"></span>Dotted alternative from checker</li>
        </ul>
        <div class="inspection">
          <div ref="canvas" class="graph-canvas" aria-label="Counterexample visualization"></div>
          <aside class="details" aria-label="Graph item details">
            <label for="graph-inspection">Inspect transaction or dependency</label>
            <select id="graph-inspection" :value="selectedKey" @change="selectItem($event.target.value)">
              <option value="">Select an item</option>
              <optgroup label="Transactions">
                <option v-for="node in preview.nodes" :key="node.id" :value="nodeKey(node.id)">{{ node.label }}</option>
              </optgroup>
              <optgroup label="Dependencies">
                <option v-for="edge in preview.edges" :key="edge.id" :value="edgeKey(edge.id)">{{ edgeDescription(edge) }}</option>
              </optgroup>
            </select>
            <template v-if="selectedNode">
              <h3>{{ selectedNode.label }}</h3>
              <p v-if="selectedNode.in_cycle">Part of the counterexample cycle</p>
              <pre v-if="selectedNode.ops">{{ selectedNode.ops }}</pre>
              <p v-else>No transaction operations are recorded.</p>
            </template>
            <template v-if="selectedEdge">
              <h3>{{ transactionLabel(selectedEdge.source) }} → {{ transactionLabel(selectedEdge.target) }}</h3>
              <p>{{ selectedEdge.label || 'Unlabeled dependency' }}</p>
              <p>{{ selectedEdge.style === 'dotted' ? 'Dotted alternative from checker' : 'Line style: ' + selectedEdge.style }}</p>
              <p v-if="selectedEdge.in_cycle">Part of the counterexample cycle</p>
              <el-button v-if="hasCycle && !showFull && supportsExpansion" :disabled="layoutPending" @click="toggleDerivation">
                {{ expanded ? 'Collapse derivation' : 'Expand derivation' }}
              </el-button>
            </template>
            <template v-if="parentIds.length">
              <h4>Context for</h4>
              <ul>
                <li v-for="id in parentIds" :key="id">
                  {{ edgeById.has(id) ? edgeDescription(edgeById.get(id)) : id }}
                </li>
              </ul>
            </template>
          </aside>
        </div>
      </template>
    </section>
  </main>
</template>

<style scoped>
.counterexample {
  flex: 1;
  min-width: 0;
  padding: 20px 24px;
  color: #182638;
}

.heading, .graph-toolbar, .actions, .legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.heading, .graph-toolbar { justify-content: space-between; }
.heading { align-items: flex-start; margin-bottom: 18px; }
.heading h2 { margin: 0; }
.heading p { margin: 6px 0 0; overflow-wrap: anywhere; }
.actions :deep(.el-button) { margin-left: 0; }

.notice {
  margin: 0 0 14px;
  padding: 10px 14px;
  background: #fff8e9;
  border-left: 3px solid #c58a1c;
  overflow-wrap: anywhere;
}

.notice summary { cursor: pointer; }
.notice p { margin: 0 0 10px; }
.error { background: #fff0ee; border-color: #ad351f; }

.legend {
  list-style: none;
  padding: 0;
  margin: 12px 0;
  column-gap: 18px;
  font-size: 0.87rem;
}

.legend li { display: flex; align-items: center; gap: 5px; }
.line { display: inline-block; width: 20px; border-top: 2px solid #54657a; }
.dotted { border-top-style: dotted; }

.inspection {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(220px, 320px);
  border: 1px solid #d9e2ed;
  border-radius: 8px;
  overflow: hidden;
}

.graph-canvas {
  width: 100%;
  height: clamp(360px, 64vh, 650px);
  background: #fff;
}

.details {
  padding: 14px;
  height: clamp(360px, 64vh, 650px);
  box-sizing: border-box;
  overflow: auto;
  border-left: 1px solid #d9e2ed;
  background: #f7f9fc;
  overflow-wrap: anywhere;
}

.details label { display: block; font-weight: 600; margin-bottom: 5px; }
.details select { box-sizing: border-box; width: 100%; padding: 6px; }
.details p { margin: 8px 0; }
.details pre { white-space: pre-wrap; font-size: 0.76rem; }

@media (max-width: 1040px) {
  .inspection { grid-template-columns: minmax(0, 1fr); }
  .details { max-height: 340px; height: auto; border-left: none; border-top: 1px solid #d9e2ed; }
}
</style>
