import assert from 'node:assert/strict'
import {test} from 'node:test'
import {graphTikz, visibleGraph} from './graphPresentation.js'

test('focus retains distinct cycle edges and context shared by expanded edges', () => {
    const nodes = ['a', 'b', 'c', 'd', 'e'].map(id => ({
        id, in_cycle: id === 'a' || id === 'b', relate_to: [],
    }))
    const edges = [
        {id: 'cycle-a', source: 'a', target: 'b', in_cycle: true, relate_to: []},
        {id: 'cycle-b', source: 'b', target: 'a', in_cycle: true, relate_to: []},
        {id: 'parallel', source: 'a', target: 'b', in_cycle: false, relate_to: []},
        {id: 'context', source: 'a', target: 'c', in_cycle: false, relate_to: ['cycle-a', 'cycle-b']},
        {id: 'nested', source: 'c', target: 'd', in_cycle: false, relate_to: ['context']},
    ]
    const artifact = {nodes, edges}
    const focus = visibleGraph(artifact, false, new Set(['nested', 'context']))
    assert.deepEqual(focus.edges.map(edge => edge.id), ['cycle-a', 'cycle-b'])
    assert.deepEqual(focus.nodes.map(node => node.id), ['a', 'b'])

    for (const parent of ['cycle-a', 'cycle-b']) {
        const expanded = visibleGraph(artifact, false, new Set([parent, 'context']))
        assert.deepEqual(expanded.edges.map(edge => edge.id), ['cycle-a', 'cycle-b', 'context', 'nested'])
        assert.deepEqual(expanded.nodes.map(node => node.id), ['a', 'b', 'c', 'd'])
    }
    assert.deepEqual(visibleGraph(artifact, true, new Set()), artifact)
})

test('TikZ uses safe IDs, escapes labels and retains the edge style and source', () => {
    const nodes = [
        {id: 'potentially{unsafe}', label: '\\input{bad}', x: 40, y: -40},
        {id: 'b', label: 'Txn_$2', x: 120, y: 80},
    ]
    const edges = [{
        source: nodes[0].id, target: nodes[1].id,
        fullLabel: 'WR(k_1) #2', lineStyle: 'dotted', curveOffset: 20,
    }]
    const result = graphTikz(nodes, edges, 'PolySI · run_1:bug_0\n2026-12-09T00:00:00Z')
    assert.ok(result.includes('%% PolySI · run_1:bug_0 2026-12-09T00:00:00Z'))
    assert.ok(result.includes('(n1) at (1.00,1.00) {\\textbackslash{}input\\{bad\\}}'))
    assert.ok(result.includes('Txn\\_\\$2'))
    assert.ok(result.includes('\\draw[->,dotted,bend left=20] (n1) to node[above] {WR(k\\_1) \\#2} (n2);'))
    assert.ok(!result.includes(nodes[0].id))
})
