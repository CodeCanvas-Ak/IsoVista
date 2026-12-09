"""Translate archived checker DOT to the graph API without changing the archive."""

import logging
import re
from collections import defaultdict
from threading import Lock

import pydot
from pyparsing import ParseBaseException


MAX_DOT_BYTES = 4 * 1024 * 1024
PARSE_LOCK = Lock()  # pydot 1.4 reuses one pyparsing parser.
logger = logging.getLogger(__name__)


def graph_response(name="Bug", *, counterexample=None, message=None):
    response = {"schema_version": 1, "name": name, "nodes": [], "edges": [], "warnings": []}
    if counterexample:
        response["counterexample"] = counterexample
    if message:
        response["message"] = message
    return response


def dot_text(value):
    if value is None:
        return ""
    if value.startswith('"') and value.endswith('"'):
        return value[1:-1].replace(r'\"', '"')
    return value


def display_text(value):
    if value is None:
        return ""
    if value.startswith('"') and value.endswith('"'):
        escapes = {'"': '"', '\\': '\\', 'n': '\n', 'l': '\n', 'r': '\n'}
        return re.sub(r'\\(["\\nlr])', lambda match: escapes[match[1]], value[1:-1])
    return value


def dot_items(graph):
    yield graph
    for subgraph in graph.get_subgraphs():
        yield from dot_items(subgraph)


def cycle_mark(element, issues):
    mark = dot_text(element.get("in_cycle")).lower()
    if mark not in ("", "true", "false"):
        issues["invalid cycle markers"] += 1
    return mark == "true"


def operations(element):
    value = display_text(element.get("ops"))
    if value.startswith("[Operation(") and value.endswith(")]"):
        value = value[1:-1]
    return re.sub(r"transaction=Transaction\(id=\d+\), ", "",
                  value.replace("), Operation(", ")\nOperation("))


def relations(element):
    return [ref.strip() for ref in dot_text(element.get("relate_to")).split(", ") if ref.strip()]


def resolve_relations(items, candidates, issues):
    for item in items:
        resolved = []
        for ref in item["relate_to"]:
            matches = candidates.get(ref, [])
            # The checkers refer to the main dependency, even when a dotted
            # alternative shares its raw endpoint-based identifier.
            if len(matches) > 1:
                regular = [edge for edge in matches if edge["style"] != "dotted"]
                matches = regular or matches
            if len(matches) == 1:
                resolved.append(matches[0]["id"])
            else:
                issues["ambiguous derivation references" if matches else "missing derivation targets"] += 1
        item["relate_to"] = list(dict.fromkeys(resolved))


def translate(graph, response):
    issues = defaultdict(int)
    node_attributes = defaultdict(dict)
    raw_edges = []
    for scope in dot_items(graph):
        for node in scope.get_nodes():
            raw_id = node.get_name()
            if raw_id in ("node", "edge", "graph", '"\\n"', '"\n"'):
                continue  # DOT defaults and a pydot newline artifact.
            node_id = dot_text(raw_id)
            node_attributes[node_id].update(node.get_attributes())
        raw_edges.extend(scope.get_edges())

    nodes = {
        node_id: {
            "id": node_id, "label": display_text(attributes.get("label")) or node_id,
            "ops": operations(attributes), "relate_to": relations(attributes), "in_cycle": cycle_mark(attributes, issues),
        }
        for node_id, attributes in node_attributes.items()
    }
    edge_rows = []
    for edge in raw_edges:
        # Checker archives use simple named endpoints. Unsupported DOT endpoint
        # groups can still be inspected through the raw archive.
        endpoints = (edge.get_source(), edge.get_destination())
        if not all(isinstance(endpoint, str) for endpoint in endpoints):
            issues["unsupported grouped edge endpoints"] += 1
            continue
        source, target = map(dot_text, endpoints)
        for node_id in (source, target):
            if node_id not in nodes:
                nodes[node_id] = {"id": node_id, "label": node_id, "ops": "", "relate_to": [], "in_cycle": False}
        raw_id = dot_text(edge.get("id")) or f"{source} -> {target}"
        label = display_text(edge.get("label")).replace("\n", " ").strip()
        edge_rows.append((raw_id, {
            "source": source, "target": target,
            "label": re.sub(r"\b(WR|WW|RW)\s+(\d+)\b", r"\1(k\2)", label),
            "relate_to": relations(edge), "style": dot_text(edge.get("style")) or "solid",
            "in_cycle": cycle_mark(edge, issues),
        }))

    reserved_ids = set(nodes).union(raw_id for raw_id, _ in edge_rows)
    used_ids = set(nodes)
    candidates = defaultdict(list)
    edges = []
    for index, (raw_id, edge) in enumerate(edge_rows, 1):
        edge_id = raw_id
        if edge_id in used_ids:
            edge_id = f"edge-{index}"
            while edge_id in reserved_ids:
                edge_id += "-"
        used_ids.add(edge_id)
        edge["id"] = edge_id
        candidates[raw_id].append(edge)
        edges.append(edge)

    resolve_relations([*nodes.values(), *edges], candidates, issues)
    issues["transactions without archived operations"] = sum(not node["ops"] for node in nodes.values())
    issues["dependencies without archived labels"] = sum(not edge["label"] for edge in edges)
    response["nodes"] = list(nodes.values())
    response["edges"] = edges
    response["warnings"].extend(f"Graph contains {count} {issue}." for issue, count in issues.items() if count)
    if not nodes:
        response["message"] = "The archived DOT contains no displayable transactions."
    elif not any(edge["in_cycle"] for edge in edges):
        response["warnings"].append("The archived graph has no marked cycle edges. The full graph is available.")
    return response


def read_dot(path):
    response = graph_response(counterexample={"format": "dot", "ref": "conflict.dot"})
    try:
        with open(path, "rb") as stream:
            source = stream.read(MAX_DOT_BYTES + 1)
        if len(source) > MAX_DOT_BYTES:
            response["message"] = "The conflict graph exceeds the 4 MiB preview limit. Download the original DOT."
            return response
        source_text = source.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")
        with PARSE_LOCK:
            # pydot 1.4's public wrapper accepts a valid prefix followed by
            # malformed DOT. Require its grammar to consume the whole file.
            parser = pydot.dot_parser
            parser.top_graphs = []
            try:
                graphs = parser.graph_definition().parseWithTabs().parseString(source_text, parseAll=True)
            finally:
                parser.top_graphs = []
        if not graphs or len(graphs) != 1 or graphs[0].get_type() != "digraph":
            response["message"] = "Conflict graph could not be parsed as a single directed DOT graph."
            return response
        response["name"] = dot_text(graphs[0].get_name())
        return translate(graphs[0], response)
    except (OSError, ValueError, TypeError, AttributeError, RecursionError, ParseBaseException) as error:
        logger.warning("Could not read conflict graph: %s", type(error).__name__)
        response["message"] = "Conflict graph could not be parsed. Download the original DOT for inspection."
        return response
