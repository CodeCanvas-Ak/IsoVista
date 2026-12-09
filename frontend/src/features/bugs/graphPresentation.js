export function visibleGraph(graph, fullGraph, expandedEdges) {
    if (fullGraph) return {nodes: graph.nodes, edges: graph.edges}

    const related = new Map()
    for (const edge of graph.edges) {
        for (const parent of edge.relate_to) {
            if (!related.has(parent)) related.set(parent, [])
            related.get(parent).push(edge)
        }
    }
    const edges = graph.edges.filter(edge => edge.in_cycle)
    const seen = new Set(edges.map(edge => edge.id))
    const activeExpansions = new Set()
    for (const edge of edges) {
        if (!expandedEdges.has(edge.id)) continue
        activeExpansions.add(edge.id)
        for (const child of related.get(edge.id) ?? []) {
            if (!seen.has(child.id)) {
                seen.add(child.id)
                edges.push(child)
            }
        }
    }
    const endpoints = new Set(edges.flatMap(edge => [edge.source, edge.target]))
    const nodes = graph.nodes.filter(node => node.in_cycle || endpoints.has(node.id)
        || node.relate_to.some(id => activeExpansions.has(id)))
    return {nodes, edges}
}

const texCharacters = {
    '\\': '\\textbackslash{}', '{': '\\{', '}': '\\}', '#': '\\#', '$': '\\$',
    '%': '\\%', '&': '\\&', '_': '\\_', '^': '\\textasciicircum{}',
    '~': '\\textasciitilde{}', '<': '\\textless{}', '>': '\\textgreater{}',
}

function texText(value) {
    return value.replace(/[\\{}#$%&_^~<>]/g, char => texCharacters[char]).replace(/\s+/g, ' ')
}

export function graphTikz(nodes, edges, source) {
    const names = new Map(nodes.map((node, index) => [node.id, `n${index + 1}`]))
    const body = nodes.map(node =>
        `\\node[draw] (${names.get(node.id)}) at (${(node.x / 40).toFixed(2)},${(-node.y / 40).toFixed(2)}) {${texText(node.label)}};`,
    )
    for (const edge of edges) {
        const options = ['->']
        if (['dotted', 'dashed'].includes(edge.lineStyle)) options.push(edge.lineStyle)
        if (edge.source === edge.target) options.push('loop above')
        else if (edge.curveOffset > 0) options.push(`bend left=${Math.min(70, edge.curveOffset)}`)
        else if (edge.curveOffset < 0) options.push(`bend right=${Math.min(70, -edge.curveOffset)}`)
        body.push(`\\draw[${options.join(',')}] (${names.get(edge.source)}) to node[above] {${texText(edge.fullLabel)}} (${names.get(edge.target)});`)
    }
    return [
        '\\documentclass[tikz]{standalone}',
        `%% ${source.replace(/\s+/g, ' ')}`,
        '\\begin{document}', '\\begin{tikzpicture}[font=\\small]',
        ...body, '\\end{tikzpicture}', '\\end{document}', '',
    ].join('\n')
}
