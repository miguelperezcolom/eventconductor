"""Pins the release workflow's SHA256SUMS job (build-and-publish.yml, job `checksums`).

SHA256SUMS is only worth publishing if it is written after every asset is on the release and lists all of
them. These tests fail when a job starts attaching a file the checksums job does not wait for or does not
require by name, or when the checksums job starts building things itself.

Run: python3 -m unittest discover -s .github/scripts -p 'test_*.py'   (no dependencies: plain text matching,
like the workflow-permissions check next to it).
"""
import pathlib
import re
import unittest

WORKFLOW = pathlib.Path(__file__).resolve().parents[1] / "workflows" / "build-and-publish.yml"


def jobs(text):
    """Job name -> its block of text (from `  name:` to the next job), comments removed."""
    body = text.split("\njobs:\n", 1)[1]
    parts = re.split(r"(?m)^  ([A-Za-z0-9_-]+):\s*$", body)
    blocks = {}
    for name, block in zip(parts[1::2], parts[2::2]):
        blocks[name] = "\n".join(line for line in block.splitlines() if not line.lstrip().startswith("#"))
    return blocks


def needs(block):
    match = re.search(r"(?m)^    needs: (.+)$", block)
    if not match:
        return []
    value = match.group(1).strip()
    return [n.strip() for n in value.strip("[]").split(",")] if value.startswith("[") else [value]


class ChecksumsJob(unittest.TestCase):
    longMessage = False  # the message names the file; the whole job block would bury it

    @classmethod
    def setUpClass(cls):
        cls.jobs = jobs(WORKFLOW.read_text(encoding="utf-8"))
        cls.checksums = cls.jobs["checksums"]

    def uploaders(self):
        return [name for name, block in self.jobs.items() if name != "checksums" and "gh release upload" in block]

    def test_it_waits_for_every_job_that_attaches_a_release_asset(self):
        self.assertTrue(self.uploaders(), "no job attaches anything: the test is reading the wrong file")
        for job in self.uploaders():
            self.assertIn(job, needs(self.checksums), f"checksums must need {job}, which attaches release assets")

    def test_it_runs_only_when_they_succeeded(self):
        self.assertNotRegex(self.checksums, r"(?m)^    if: .*(always|cancelled)\(\)",
                            "a SHA256SUMS written after a failed part would miss its files")

    def test_it_requires_every_file_the_workflow_attaches_by_name(self):
        for job in self.uploaders():
            for step in re.split(r"(?m)^      - ", self.jobs[job]):
                for name in re.findall(r'name="(eventconductor-[^"]+)"', step):
                    self.assertIn(f'"{name}"', self.checksums, f"{job} attaches {name}")
                    if '"$RUNNER_TEMP/$name.sha256"' in step:
                        self.assertIn(f'"{name}.sha256"', self.checksums, f"{job} attaches {name}.sha256")
            for sbom in re.findall(r'cyclonedx-json=\$RUNNER_TEMP/sbom/([^"]+)"', self.jobs[job]):
                expected = sbom.replace("${platform}", "linux-${arch}")
                self.assertIn(f'("{expected}")', self.checksums, f"{job} attaches {sbom}")

    def test_it_lists_every_asset_and_checks_its_own_list(self):
        self.assertIn('sha256sum -- "${assets[@]}" > "$RUNNER_TEMP/SHA256SUMS"', self.checksums)
        self.assertIn('sha256sum --check --strict "$RUNNER_TEMP/SHA256SUMS"', self.checksums)
        self.assertIn('gh release upload "$RELEASE_TAG" "$RUNNER_TEMP/SHA256SUMS"', self.checksums)

    def test_only_it_writes_sha256sums(self):
        for name, block in self.jobs.items():
            if name != "checksums":
                self.assertNotIn("SHA256SUMS", block, f"{name} must leave SHA256SUMS to the checksums job")

    def test_it_builds_nothing_and_holds_no_signing_identity(self):
        for forbidden in ("actions/checkout", "mvn ", "docker ", "npm ", "id-token: write", "attestations: write"):
            self.assertNotIn(forbidden, self.checksums, forbidden)
        self.assertRegex(self.checksums, r"(?m)^      contents: write")


if __name__ == "__main__":
    unittest.main()
