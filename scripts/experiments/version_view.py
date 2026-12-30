"""Desktop comparison of measured version chains and history-only verdicts."""
from html import escape
from pathlib import Path

from version_order import SI, SER


def arcs(txns, deps, spec):
    for i in txns:
        yield (f"S{i}", f"C{i}", "") if spec == SI else (f"T{i}", None, "")
    groups = {}
    for kind, key, source, target, _ in deps:
        groups.setdefault((kind, source, target), set()).add(key)
    for (kind, source, target), keys in groups.items():
        numbers = sorted(keys)
        if len(keys) > 2 and numbers[-1] - numbers[0] + 1 == len(keys):
            keys_label = f"K{numbers[0]}-K{numbers[-1]}"
        else:
            keys_label = ",".join(f"K{k}" for k in numbers)
        label = f"{keys_label} {kind}" if kind != "SO" else "SO"
        if spec == SER:
            yield f"T{source}", f"T{target}", label
        elif kind == "RW":
            yield f"S{source}", f"C{target}", label
        else:
            yield f"C{source}", f"S{target}", label


def chains(versions):
    return "　".join(f"K{k}　" + " → ".join(f"T{i}" for i in chain)
                    for k, chain in enumerate(versions, 1))


def render_versions(data, confirmed, render_arcs):
    tabs, panels = [], []
    txns = [i for session in data["transactions"] for i in session]
    for index, (name, row) in enumerate(data["cases"].items()):
        title = {"directed": "目标顺序", "serial": "固定 WW 串行对照"}.get(name, "版本顺序 " + name[6:])
        tabs.append(f'<button data-id="{index}" aria-pressed="{str(not index).lower()}">{title}</button>')
        cards = []
        for spec, title in ((SER, "串行化"), (SI, "快照隔离")):
            proof = row["predictions"][spec]
            outcome = proof["expected"]
            label = "接受" if outcome == "accept" else "拒绝"
            status = f'{confirmed[spec][name][outcome]} 次检查' if spec in confirmed else "仅模型预测"
            fixed = row["fixed_order"][spec]
            note = "实测版本顺序下有环" if fixed["cycle"] else "实测版本顺序下无环"
            if outcome == "accept" and fixed["cycle"]:
                note += "。历史可由另一顺序解释<br>" + chains(proof["versions"])
            elif outcome == "reject":
                note += (f'。已排除全部 {proof["checked"]} 种版本组合' if "checked" in proof
                         else "。约束搜索已排除所有版本顺序")
            svg = render_arcs(list(arcs(txns, row["dependencies"], spec)))
            cards.append(f'<article><h2>{title}<b class="{outcome}">历史{label} · {status}</b></h2>'
                         f'<div class="diagram">{svg}</div><footer>{note}</footer></article>')
        changed = {(c["txn"], c["op"]) for c in row["changed_reads"]}
        table = []
        for r in row["reads"]:
            marked = (r["reader"], r["op"]) in changed
            css = ' class="changed"' if marked else ""
            src = f'T{r["source"]}' if r["source"] else "初始版本"
            if r["source"] == r["reader"]:
                src += "（本地写）"
            table.append(f'<tr{css}><td>T{r["reader"]} / {r["op"]}{" *" if marked else ""}</td>'
                         f'<td>K{r["key"]}</td><td>{r["value"]}</td><td>{src}</td>'
                         f'<td>{r["read_line"]} / {r["write_line"] or "—"}</td></tr>')
        writes = []
        for k, chain in enumerate(row["writes"], 1):
            entries = []
            for w in chain:
                values = [str(op["value"]) for op in w["intermediate"]] + [str(w["value"])]
                entries.append(f'T{w["txn"]} 写 {"、".join(values)}（提交行 {w["commit_line"]}）')
            details = "　→　".join(entries)
            writes.append(f"<tr><td>K{k}</td><td>{details}</td></tr>")
        write_table = f'<table>{"".join(writes)}</table>'
        if len(writes) > 5:
            write_table = (f'<details><summary>展开 {len(writes)} 个键的写值与提交行</summary>'
                           f'{write_table}</details>')
        hidden = "hidden" if index else ""
        panels.append(f'<section {hidden}><article><h2>实测写入顺序</h2>{write_table}</article>'
                      f'<div class="grid">{"".join(cards)}</div><article><h2>读来源'
                      f'<small>相对目标改变 {len(changed)} 处读值</small></h2><table><thead><tr>'
                      '<th>事务 / 操作</th><th>键</th><th>读值</th><th>来源</th><th>trace.jsonl 行号（读 / 写）</th>'
                      f'</tr></thead><tbody>{"".join(table)}</tbody></table>'
                      f'<footer>历史 SHA-256　{escape(row["history"])}</footer></article></section>')
    sequence = " → ".join(f"T{i}" for i in data["serial_order"])
    count = str(data["feasible_orders"]) if data["exhaustive"] else f'至少 {data["feasible_lower_bound"]}'
    layout = "　 /　".join(" → ".join(f"T{i}" for i in row) for row in data["transactions"])
    summary = (f'{data["sessions"]} 个会话　·　{len(txns)} 笔事务　·　逐键组合 {data["combinations"]:,} 种　·　{count} 种可行采集顺序'
               f'　·　{escape(data["isolation"])}<p>会话划分　{layout}</p><p>保持目标 WW 和会话顺序，串行执行最少改变 '
               f'<strong>{data["minimum_changed_reads"]}</strong> 处读值　{sequence}</p>')
    template = Path(__file__).with_name("graph_view.html").read_text(encoding="utf-8")
    return (template.replace("事务依赖图对照", "多写者版本顺序对照")
            .replace("<!--legend-->", "图中采用实测版本顺序。历史判定允许其他版本顺序。SO 表示会话顺序，WW 表示相邻版本。")
            .replace("<!--summary-->", summary).replace("<!--tabs-->", "".join(tabs))
            .replace("<!--panels-->", "".join(panels)))
