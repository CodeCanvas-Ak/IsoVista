"""Render a verified graph comparison as a standalone, offline HTML page."""
import subprocess
from html import escape
from pathlib import Path

import dependency_graph as graph


def diagram(n, edges, spec, changed):
    arcs = []
    if spec == graph.SI:
        arcs.extend((f"S{i}", f"C{i}", "") for i in range(1, n + 1))
    else:
        arcs.extend((f"T{i}", None, "") for i in range(1, n + 1))
    for k, edge in enumerate(edges, 1):
        if spec == graph.SER:
            a, b = f"T{edge.source}", f"T{edge.target}"
        elif edge.kind == "RW":
            a, b = f"S{edge.reader}", f"C{edge.writer}"
        else:
            a, b = f"C{edge.writer}", f"S{edge.reader}"
        arcs.append((a, b, f"K{k} {edge.kind}" + (" *" if k in changed else "")))
    return render_arcs(arcs)


def render_arcs(arcs):
    # Mark every arc lying on a directed cycle, including overlapping cycles.
    reached = {x: set() for a, b, _ in arcs for x in (a, b) if x}
    for a, b, _ in arcs:
        if b:
            reached[a].add(b)
    for pivot in reached:
        for destinations in reached.values():
            if pivot in destinations:
                destinations.update(reached[pivot])
    lines = ['digraph G { rankdir=LR; bgcolor="transparent"; nodesep=.35; ranksep=.55;',
             'node [shape=circle style=filled fillcolor="#e5f3ee" color="#18705c" fontcolor="#123b35" fontname="Arial"];',
             'edge [fontname="Arial" fontsize=11 arrowsize=.7];']
    for a, b, label in arcs:
        if not b:
            lines.append(f"{a};")
            continue
        color = "#bc412d" if a in reached[b] else "#43647b"
        style = "dashed" if not label else "solid"
        lines.append(f'{a} -> {b} [label="{label}" color="{color}" fontcolor="{color}" style={style} penwidth=1.6];')
    lines.append("}")
    svg = subprocess.check_output(["dot", "-Tsvg"], input="\n".join(lines).encode(), timeout=30).decode()
    return svg[svg.index("<svg"):]


def render(data, confirmed):
    if "transactions" in data:
        from version_view import render_versions
        return render_versions(data, confirmed, render_arcs)
    tabs, panels = [], []
    for index, (name, row) in enumerate(data["cases"].items()):
        title = {"directed": "目标交错", "serial": "最接近的串行对照"}.get(name, "翻转 K" + name[5:])
        tabs.append(f'<button data-id="{index}" aria-pressed="{str(not index).lower()}">{title}</button>')
        changed = {x["key"] for x in row["changed_reads"]}
        cards = []
        for spec, title in ((graph.SER, "串行化"), (graph.SI, "快照隔离")):
            proof = row["predictions"][spec]
            outcome = proof["expected"]
            caption = "接受" if outcome == "accept" else "拒绝"
            status = f'{confirmed[spec][name][outcome]} 次检查' if spec in confirmed else "仅模型预测"
            svg = diagram(data["sessions"], row["edges"], spec, changed)
            sequence = " → ".join(map(str, proof["cycle"] or proof["order"]))
            kind = "示例环" if proof["cycle"] else "可行顺序"
            cards.append(f'<article><h2>{title}<b class="{outcome}">{caption} · {status}</b></h2>'
                         f'<div class="diagram">{svg}</div><footer>{kind}　{sequence}</footer></article>')
        table = []
        for k, edge in enumerate(row["edges"], 1):
            info = row["evidence"][k]
            reader, writer = edge.reader, edge.writer
            css = ' class="changed"' if k in changed else ""
            table.append(f'<tr{css}><td>K{k}{" *" if k in changed else ""}</td><td>{edge.kind}</td>'
                         f'<td>T{reader} 读到 {info["value"]}</td><td>T{writer} 写入 1</td>'
                         f'<td>{info["read_line"]} / {info["write_line"]}</td></tr>')
        hidden = "hidden" if index else ""
        panels.append(f'<section {hidden}><div class="grid">{"".join(cards)}</div>'
                      f'<article><h2>读写证据 <small>相对目标改变 {len(changed)} 处读值</small></h2>'
                      '<div class="scroll"><table><thead><tr><th>键</th><th>依赖</th><th>读操作</th>'
                      '<th>写操作</th><th>trace.jsonl 行号（读 / 写）</th></tr></thead>'
                      f'<tbody>{"".join(table)}</tbody></table></div>'
                      f'<footer>历史 SHA-256　{escape(row["history"])}</footer></article></section>')
    sequence = " → ".join(f"T{i}" for i in data["serial_order"])
    summary = (f'{data["sessions"]} 个会话　·　{len(panels)} 份采集　·　{escape(data["isolation"])}'
               f'<p>串行执行最少改变 <strong>{data["minimum_changed_reads"]}</strong> 处读值　'
               f'最优顺序之一　{sequence}</p>')
    if data["infeasible"]:
        summary += "<p>无可行调度，未采集　" + escape(", ".join(data["infeasible"])) + "</p>"
    template = Path(__file__).with_name("graph_view.html").read_text(encoding="utf-8")
    return template.replace("<!--summary-->", summary).replace("<!--tabs-->", "".join(tabs)).replace(
        "<!--panels-->", "".join(panels))
