import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from duty_run import prepare
from predicate import read


class DutyEnvironmentTest(unittest.TestCase):
    def test_drift_requires_an_explicit_comparison_and_offline_never_inspects_docker(self):
        with tempfile.TemporaryDirectory() as folder, patch("duty_run.docker_json") as inspect:
            base = Path(folder)

            def invoke(name, *args):
                with patch("sys.argv", ["duty", "--output", str(base / name), *args]):
                    prepare(__file__, "test", "local")

            inspect.return_value = [{"Id": "original"}]
            invoke("capture")
            source = str(base / "capture")
            inspect.return_value = [{"Id": "changed"}]
            with self.assertRaises(SystemExit):
                invoke("blocked", "--recheck", source)
            self.assertFalse((base / "blocked").exists())
            invoke("compare", "--recheck", source, "--allow-version-change")
            self.assertEqual(["image"], read(base / "compare/environment.json")["changes"])
            inspect.reset_mock()
            invoke("report", "--report-only", source)
            inspect.assert_not_called()
