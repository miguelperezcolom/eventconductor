"""python3 -m unittest discover -s modules/workflow-chaos/campaign"""
import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import campaign  # noqa: E402


class SummarizeTest(unittest.TestCase):

    def test_only_the_reports_of_the_folder_are_summarized(self):
        """The folder also holds each cell's compose file and process dump; the first broke the CI summary."""
        report = {"label": "embedded-postgres-s7", "verdict": "PASS", "seed": 7, "acknowledged": 360,
                  "faultsInjected": 8, "servedByTransport": {"embedded": 70}, "failures": {}}
        with tempfile.TemporaryDirectory() as folder:
            for name, content in {"embedded-postgres-s7.json": report, "embedded-postgres-s7.procs.json": [],
                                  ".compose-embedded-postgres.json": {"services": {}}}.items():
                with open(os.path.join(folder, name), "w") as f:
                    json.dump(content, f)
            out = io.StringIO()
            with mock.patch.object(sys, "argv", ["campaign.py", "summarize", folder]), contextlib.redirect_stdout(out):
                self.assertEqual(0, campaign.main())
        rows = out.getvalue().splitlines()[2:]
        self.assertEqual(1, len(rows))
        self.assertIn("embedded-postgres-s7", rows[0])


class SettledTest(unittest.TestCase):

    def test_a_failed_saga_is_not_over_until_it_is_rolled_back(self):
        saga = {"expect": "COMPENSATED"}
        self.assertFalse(campaign.settled(saga, "ERROR"))
        self.assertTrue(campaign.settled(saga, "COMPENSATED"))
        self.assertTrue(campaign.settled(saga, "COMPENSATION_FAILED"))
        self.assertTrue(campaign.settled({"expect": "ERROR"}, "ERROR"))
        self.assertTrue(campaign.settled({"expect": "COMPLETED"}, "ERROR"))  # wrong, and final: reconcile says so
        self.assertFalse(campaign.settled(saga, "RUNNING"))


if __name__ == "__main__":
    unittest.main()
