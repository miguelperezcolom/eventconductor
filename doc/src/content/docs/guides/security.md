---
title: Security
description: "Security at a glance: how to report a vulnerability, which versions get fixes, how advisories are published, what CI scans and how to verify an EventConductor release."
---

This page brings together everything about EventConductor's security in one place. It says how to report
a problem, which releases receive fixes, how a reported vulnerability becomes a fixed release and an
advisory, what is checked on every change, and how to verify what you run. How we develop securely,
practice by practice, is in [Secure development lifecycle](/guides/secure-development-lifecycle/). What the
engine refuses by default, and the switches that open it, are in [Secure by default](/guides/security-defaults/).

## Report a vulnerability

Do **not** open a public issue, and do not post it on Discord (the channel is public). Use GitHub's private
vulnerability reporting: [**Report a vulnerability**](https://github.com/miguelperezcolom/eventconductor/security/advisories/new).
Tell us the affected component (engine, forms, MCP, workers, plugins…), the version or commit, how to
reproduce it, and the impact you see.
[`SECURITY.md`](https://github.com/miguelperezcolom/eventconductor/blob/main/SECURITY.md) has the details,
what the adversarial suite already covers, and what is out of scope.

| Step | Target |
|---|---|
| Acknowledgement | within 72 hours |
| Severity | assessed with CVSS |
| Fixed release | critical: 7 days · high: 30 days · medium: 90 days · low: the next convenient release |

## Supported versions and patches

Only the **latest release** receives security fixes, so the fix for an older version is the upgrade.
Breaking changes, including a default that becomes stricter, are marked as such in the
[CHANGELOG](https://github.com/miguelperezcolom/eventconductor/blob/main/CHANGELOG.md), so you can see what an
upgrade asks of you. When users depend on older minors, this policy will add a supported previous minor, as
Mateu's does.

## How a vulnerability is handled

1. **Private until fixed.** The fix and its regression test are developed privately. Nothing about the
   vulnerability appears in a public branch, issue or chat before the fixed release is out.
2. **Neutral changes.** The fix reaches the public repository in a release pull request. Its commit
   messages describe the new behaviour, not the attack.
3. **Release, then advisory.** The fixed version is published (Maven Central, the container images, the IDE
   plugins and the Helm chart). Then a GitHub security advisory is published. It names the affected and fixed versions,
   the impact, the CVSS score, any workaround and the reporter's credit. A CVE is requested for it.
   Advisories describe the problem and how to upgrade. They never contain an exploit recipe.
4. **Learn from it.** Every fixed vulnerability adds a regression test (an adversarial case in `TESTING.md §8`
   for a new door). We search for the same kind of bug elsewhere, and the
   [threat model](/guides/secure-development-lifecycle/#2-design-threat-model) is updated.

Published advisories are listed at
[github.com/miguelperezcolom/eventconductor/security/advisories](https://github.com/miguelperezcolom/eventconductor/security/advisories).

## What is checked

| When | Check | Status |
|---|---|---|
| Every pull request (required) | Build and tests, the distributed suite (Testcontainers), the browser suite (Playwright, with stored-XSS journeys) | ✅ |
| Every pull request (required) | CodeQL (Java/Kotlin, JavaScript/TypeScript) | ✅ |
| Every pull request (required) | Trivy configuration scan (Helm, Kubernetes, Docker) and secret scan; Helm chart lint | ✅ |
| Every pull request | Dependency review: new dependencies with a known high or critical vulnerability, or a licence outside the allow-list, are refused | ✅ |
| Every pull request | Chaos smoke: two cells, three minutes of load with faults | ✅ informational |
| Every push | Secret scanning with push protection | ✅ |
| Nightly / weekly | Chaos matrix every night (a release is refused unless the latest nightly passed); 2-hour soak weekly; OpenSSF Scorecard; OWASP ZAP **baseline** (passive) against a running app; CodeQL on unchanged code | ✅ |
| Every release | Images scanned with Trivy before any is pushed; HIGH or CRITICAL findings stop the release | ✅ |
| Periodically | Adversarial bug-hunting rounds: deliberate misuse across databases, modes, transports and security settings | ✅ two rounds in December 2026 |
| Planned | A second static-analysis engine (Semgrep, SpotBugs with FindSecBugs), fuzzing of definition loading and the expression sandbox, an active ZAP API scan, `SHA256SUMS` on releases | 🔜 |

## Verify what you run

Every release is built by GitHub Actions from a tagged commit:

- **Container images** are signed with cosign (keyless, Sigstore).
- **Jars and images** carry SLSA build-provenance attestations. Check one with `gh attestation verify`.
- **CycloneDX SBOMs** (the Maven modules, and each image) are attached to the GitHub release.
- **Maven Central** artifacts carry the project's GPG signature.

Commands, step by step: [Verifying a release](/guides/verifying-releases/).

## Securing your deployment

- [Secure by default](/guides/security-defaults/): authentication on every door, verified tokens, who a
  process runs for, secrets only from configuration, signed webhooks, and the laptop switches in one table.
- [Sensitive data and encryption](/guides/sensitive-data-and-encryption/): sealed variables, masking, key rotation.
- [Namespaces](/guides/namespaces/): isolation between teams.
- [Stored credentials](/guides/credentials/): connector credentials bound to hosts.
