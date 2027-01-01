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


class FetchImagesTest(unittest.TestCase):

    def fetch(self, pulls):
        """Runs it with a file of three services; pulls: what each download does, in order."""
        pulls, asked = list(pulls), []

        def sh(*args, **kw):
            if args[1] == "image":
                return "abc\n" if args[-1] == "here:1" else ""
            asked.append(args[-1])
            if pulls.pop(0) == "cut":
                raise RuntimeError("short read: unexpected EOF")
            return ""

        with tempfile.TemporaryDirectory() as folder, mock.patch.object(campaign, "sh", sh), \
                mock.patch.object(campaign.time, "sleep"), contextlib.redirect_stdout(io.StringIO()):
            path = os.path.join(folder, "compose.json")
            with open(path, "w") as f:
                json.dump({"services": {"a": {"image": "here:1"}, "b": {"image": "ours:local"}, "c": {"image": "far:1"}}}, f)
            try:
                campaign.fetch_images(path)
            except RuntimeError:
                asked.append("gave up")
        return asked

    def test_a_cut_download_is_tried_again_and_only_what_is_missing_is_downloaded(self):
        self.assertEqual(["far:1", "far:1"], self.fetch(["cut", "ok"]))

    def test_a_download_that_never_works_is_said(self):
        self.assertEqual(["far:1"] * 4 + ["gave up"], self.fetch(["cut"] * 4))


if __name__ == "__main__":
    unittest.main()
