"""Offline checks for smoke runner staging and result recovery."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import run


class RunnerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def test_result_survives_truncated_log(self):
        logs = self.root / "logs"
        logs.mkdir()
        (logs / "latest.log").write_text("PROBLEM: stuck 7 seconds\nBENCHMARK_RESULT pass=true")
        self.assertIsNone(run.parse_log(self.root)[0])
        (self.root / "suite-result.txt").write_text(
            "SUITE_RESULT id=example/123 pass=false script_pass=true checks=failed elapsed_ms=7200 "
            "blocks_moved=6 stuck_count=1 interrupts_handled=0 deaths=0 reason=block left")
        result, error = run.parse_log(self.root)
        self.assertIsNone(error)
        self.assertFalse(result["pass"])
        self.assertEqual(result["reason"], "block left")
        self.assertEqual(result["problems"], ["stuck N seconds"])

    def test_staged_names_are_disjoint(self):
        libs = self.root / "build" / "libs"
        libs.mkdir(parents=True)
        for name in ("manhattan-testbridge-1", "manhattan-1", "liskov", "api"):
            (libs / (name + ".jar")).write_bytes(name.encode())
        base = {"mods": [{"modrinth": {"project_id_or_slug": "fabric-api"}}]}
        names = set()
        with patch.object(run, "REPO", str(self.root)), \
                patch.object(run.waves, "liskov_jar", return_value=str(libs / "liskov.jar")), \
                patch.object(run, "cached_fabric_api", return_value=str(libs / "api.jar")):
            for k in range(2):
                case = {"id": "test/%d" % k}
                inst = run.instance(case, "test__%d.json" % k, str(self.root / str(k)), k, base, "1", 2048)
                for mod in inst["mods"]:
                    jar = Path(mod["local_path"])
                    self.assertTrue(jar.is_file())
                    self.assertNotIn(jar.name, names)
                    names.add(jar.name)
        self.assertEqual(len(names), 8)


if __name__ == "__main__":
    unittest.main()
