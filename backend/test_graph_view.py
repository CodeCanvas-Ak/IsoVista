import tempfile
import unittest
from pathlib import Path

from backend.graph_view import MAX_DOT_BYTES, read_dot


class GraphViewTest(unittest.TestCase):
    def test_parallel_edges_and_derivation_references(self):
        with tempfile.TemporaryDirectory() as tmp:
            dot = Path(tmp) / "conflict.dot"
            original = (r'''digraph Anomaly {
                node [shape=box];
                a [label="Txn\nA", ops="[Operation(type=WRITE, value=\"v[1]\")]", in_cycle="true"];
                b [in_cycle=true];
                a -> b [id="a -> b", label="WW 378\n", in_cycle=true];
                a -> b [id="a -> b", label="RW 378\n", style=dotted, relate_to="a -> b"];
                b -> a [id="b -> a", label="SO", in_cycle=true];
                subgraph context {
                    a;
                    b -> c [id="b -> c", relate_to="a -> b, missing edge", in_cycle=unknown];
                }
            }''').encode("utf-8")
            dot.write_bytes(original.replace(b"\n", b"\r\n"))
            result = read_dot(dot)

            nodes = {node["id"]: node for node in result["nodes"]}
            self.assertEqual({"a", "b", "c"}, set(nodes))
            self.assertEqual("Txn\nA", nodes["a"]["label"])
            self.assertIn('"v[1]"', nodes["a"]["ops"])
            self.assertIs(True, nodes["a"]["in_cycle"])
            regular, dotted, back, incomplete = result["edges"]
            self.assertEqual(4, len({edge["id"] for edge in result["edges"]}))
            self.assertEqual("WW(k378)", regular["label"])
            self.assertEqual("solid", regular["style"])
            self.assertEqual("dotted", dotted["style"])
            self.assertEqual([regular["id"]], dotted["relate_to"])
            self.assertEqual([regular["id"]], incomplete["relate_to"])
            self.assertIs(True, back["in_cycle"])
            self.assertIs(False, incomplete["in_cycle"])
            for issue in ("invalid cycle markers", "missing derivation targets", "without archived labels"):
                self.assertTrue(any(issue in warning for warning in result["warnings"]))

    def test_invalid_empty_and_oversized_dot_report_without_preview(self):
        with tempfile.TemporaryDirectory() as tmp:
            dot = Path(tmp) / "conflict.dot"
            for source, message in ((b"digraph { a -", "could not be parsed"),
                                    (b"digraph { a -> b } digraph {", "could not be parsed"),
                                    (b"digraph {}", "no displayable transactions"),
                                    (b"\xff", "could not be parsed"),
                                    (b" " * (MAX_DOT_BYTES + 1), "preview limit")):
                with self.subTest(message=message):
                    dot.write_bytes(source)
                    result = read_dot(dot)
                    self.assertEqual(1, result["schema_version"])
                    self.assertEqual([], result["nodes"])
                    self.assertEqual([], result["edges"])
                    self.assertIn(message, result["message"])
                    self.assertEqual("dot", result["counterexample"]["format"])
                    self.assertEqual(source, dot.read_bytes())
