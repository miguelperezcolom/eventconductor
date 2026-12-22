#!/usr/bin/env python3
"""Merges the per-module SpotBugs SARIF reports (target/spotbugsSarif.json) into one SARIF run whose
locations are paths from the repository root, so code scanning can show them on the source.

Usage: merge-spotbugs-sarif.py <repository root> <output.sarif>
Prints the number of results. Part of the secure development lifecycle (report-only static analysis).
"""
import json
import os
import sys
from urllib.parse import unquote, urlparse

root = os.path.abspath(sys.argv[1])
output = sys.argv[2]
SOURCE_DIRS = ("src/main/java", "src/main/kotlin", "src/main/groovy", "target/generated-sources/annotations")

reports = []
for current, dirs, files in os.walk(root):
    dirs[:] = [d for d in dirs if d not in (".git", "node_modules")]
    if os.path.basename(current) == "target" and "spotbugsSarif.json" in files:
        reports.append(os.path.join(current, "spotbugsSarif.json"))
        dirs[:] = []

rules, results, driver = {}, [], None


def resolve(module, run, location):
    artifact = location.get("physicalLocation", {}).get("artifactLocation", {})
    uri = unquote(artifact.get("uri", ""))
    candidates = []
    base = run.get("originalUriBaseIds", {}).get(artifact.get("uriBaseId", ""), {}).get("uri")
    if base:
        parsed = urlparse(base)
        if parsed.scheme == "file":
            candidates.append(os.path.join(unquote(parsed.path), uri))
    if uri.startswith("file:"):
        candidates.append(unquote(urlparse(uri).path))
    candidates += [os.path.join(module, d, uri) for d in SOURCE_DIRS]
    for candidate in candidates:
        if os.path.isfile(candidate):
            artifact.clear()
            artifact["uri"] = os.path.relpath(candidate, root).replace(os.sep, "/")
            return
    artifact.pop("uriBaseId", None)


for report in sorted(reports):
    module = os.path.dirname(os.path.dirname(report))
    with open(report, encoding="utf-8") as f:
        sarif = json.load(f)
    for run in sarif.get("runs", []):
        run_driver = run["tool"]["driver"]
        driver = driver or {k: v for k, v in run_driver.items() if k != "rules"}
        local_rules = run_driver.get("rules", [])
        for rule in local_rules:
            rules.setdefault(rule["id"], rule)
        for result in run.get("results", []):
            # ruleIndex points into this module's rule list; the merged list is keyed by id instead
            if "ruleId" not in result and "ruleIndex" in result:
                result["ruleId"] = local_rules[result["ruleIndex"]]["id"]
            result.pop("ruleIndex", None)
            for location in result.get("locations", []):
                resolve(module, run, location)
            results.append(result)

driver = driver or {"name": "SpotBugs", "informationUri": "https://spotbugs.github.io/"}
driver["rules"] = list(rules.values())
merged = {
    "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
    "version": "2.1.0",
    "runs": [{"tool": {"driver": driver}, "results": results}],
}
with open(output, "w", encoding="utf-8") as f:
    json.dump(merged, f)
print(len(results))
