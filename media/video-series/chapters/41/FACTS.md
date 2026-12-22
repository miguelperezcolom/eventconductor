# Chapter 41 (security 1, How EventConductor is built securely)

Written 2026-12-22 on main at 35a6a5e (EventConductor 2.55.0); corrected and re-recorded 2026-12-22 on main at ce5de13. No app: two terminal scenes (`live.mjs`), the rest are cards.

| Claim | Source |
|---|---|
| Four questions per feature (who, untrusted, secrets, closed by default) | `doc/src/content/docs/guides/secure-development-lifecycle.md` §1 Requirements |
| STRIDE threat model area by area; a PR that changes a threat updates it | same page, intro and §2 |
| Review checklist of six questions for sensitive changes | same page, §3 "Security review checklist"; `.github/pull_request_template.md` |
| Trust boundaries diagram | same page, §2 "Trust boundaries" (printed by `live.mjs`) |
| Required checks on main: Build & test, Distributed suite, Browser suite, Helm chart lint, Trivy IaC + secret scan, CodeQL Java/Kotlin and JS/TS | GitHub branch protection of `main` (`gh api …/branches/main/protection`, printed by `live.mjs`) |
| Adversarial tests run in CI | `SECURITY.md` "What is tested", `TESTING.md` §8 |
| Dependency review on every PR: flags high, licence allow-list (the workflow fails, but it is NOT a required check, so the video says "flagged", not "refused") | `.github/workflows/dependency-review.yml` (`fail-on-severity: high`, `allow-licenses`) |
| ZAP baseline weekly against the running series app (passive) | `.github/workflows/zap-baseline.yml` (cron Tuesdays, target `localhost:8096`) |
| Scorecard weekly | `.github/workflows/scorecard.yml` |
| Dependabot alerts/updates; secret scanning with push protection | `.github/dependabot.yml`; repository settings (security_and_analysis: secret_scanning + push_protection enabled, checked 2026-12-22) |
| Signed images, provenance, SBOMs, pinned actions | `.github/workflows/build-and-publish.yml` (cosign, attest-build-provenance, cyclonedx); every `uses:` pinned by SHA |
| Coding agents get the security rules | `AGENTS.md` (on main since the SDL PR) |
| Semgrep on every PR and SpotBugs + FindSecBugs on main/weekly, both report-only | `.github/workflows/static-analysis.yml` (#957), SDL plan item E5 ◐ |
| "Next" items (gating the static analysis, fuzzing the definition parser, active DAST, incident runbook) — checked against main 2026-12-22: E5 ◐, E6, E7, E11 open (the runbook exists only as an outline in Mateu's canonical design doc §6.6, not on the public page) | the SDL plan, `design/secure-development-lifecycle.md` (same PR) — PLANNED, said as "next" |

Re-record when the SDL plan moves an item from "next" to done, or when the required checks change.
