# Secure development lifecycle — EventConductor companion

Status: plan, 2026-12-22. The framework (NIST SSDF ↔ OWASP SAMM ↔ Microsoft SDL), the maturity scale, the
cross-product top 10, the shared coding standard and the written processes (embargo, incident response,
variant analysis, adversarial campaigns) live in the canonical document in the Mateu repository:
[`mateu/design/secure-development-lifecycle.md`](https://github.com/miguelperezcolom/mateu/blob/master/design/secure-development-lifecycle.md).
This file holds the evidence and the items for EventConductor only. Keep the two consistent: a shared rule
changes there first.

What users read: [Security](https://miguelperezcolom.github.io/eventconductor/guides/security/) (overview,
reporting, supported versions, advisories, CI checks, verification) and
[Secure development lifecycle](https://miguelperezcolom.github.io/eventconductor/guides/secure-development-lifecycle/)
(requirements, STRIDE threat model, review checklist, SSDF practice map).

> Public repository: no unfixed vulnerability, exploit step, customer or vendor appears here. Embargoed work
> follows the embargo procedure (canonical §6.3).

## 1. Evidence (2026-12-22, `main`)

| Area | Evidence |
|---|---|
| Disclosure | `SECURITY.md` (GitHub private vulnerability reporting, enabled; ack 72 h; critical 7 d / high 30 d / medium 90 d); 9 advisories published for 2.54.0 and 2.55.0, CVE requested for each (none assigned yet) |
| Embargo practice | 2.54.0 and 2.55.0: fixes developed locally, one public release PR with neutral commits, release, then advisories without exploit recipes — not yet written down until this plan (canonical §6.3) |
| Threat model | `doc/src/content/docs/guides/secure-development-lifecycle.md` (trust boundaries; engine, workers, consoles, MCP, connectors, webhooks, security context, supply chain); `design/security-context.md` |
| Secure defaults | `doc/src/content/docs/guides/security-defaults.md`, `guides/sensitive-data-and-encryption.md` |
| Adversarial testing | `TESTING.md §8` (expression sandbox, cost budget, outbound addresses, input, size, doors, flow authorization, stored XSS in Chromium) in CI; two hunting rounds in Dec 2026 |
| Chaos | `chaos-pr.yml` (PR smoke), `chaos-nightly.yml` (matrix), `chaos-soak.yml` (weekly); release gated on a green nightly (`build-and-publish.yml`, job `chaos-gate`) |
| SAST | `codeql.yml` (java-kotlin, javascript-typescript; required checks) |
| SCA | `dependabot.yml`; `dependency-review.yml` (high+, licence allow-list) |
| Secrets | Secret scanning + push protection on; Trivy secret scan in `ci.yml` (required) |
| IaC / images | Trivy IaC scan in `ci.yml` (required); image scan gate before push in `build-and-publish.yml` |
| Release integrity | GPG on Maven Central; a `.sha256` per runner jar (hash only); CycloneDX SBOMs (Maven aggregate + syft per image) attached to the release; cosign keyless image signatures; `actions/attest-build-provenance` for jars and images; `guides/verifying-releases.md` |
| Workflow hygiene | All actions pinned by SHA; repository default token read-only, Actions cannot approve PRs; `codeql.yml` sets permissions per job; **`publish-intellij-plugin.yml`, `publish-vscode-plugin.yml`, `publish-benchmark-image.yml` have no `permissions:` block** (they inherit the read default) |
| Repository | `main` protected: 7 required checks, no force push; no required reviews; admins not bound; no CODEOWNERS |
| Runners | One self-hosted Hetzner runner, same-repository events only; fork PRs need approval (`all_external_contributors`); release and publish jobs on GitHub-hosted runners |
| DAST | `zap-baseline.yml` weekly (passive) against the series app, accepted findings in `.zap/rules.tsv` |
| Scorecard | `scorecard.yml` weekly |
| Agent instructions | No root `AGENTS.md`/`CLAUDE.md` before this pass → `AGENTS.md` added with a Security section |

## 2. Maturity (0–3)

| PO.1 | PO.2 | PO.3 | PO.4 | PO.5 | PS.1 | PS.2 | PS.3 | PW.1 | PW.2 | PW.4 | PW.5 | PW.6 | PW.7 | PW.8 | PW.9 | RV.1 | RV.2 | RV.3 | Mean |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| 2 | 1 | 3 | 3 | 2 | 2 | 3 | 3 | 3 | 2 | 2 | 2 | 1 | 2 | 2 | 3 | 2 | 2 | 2 | **2.2** |

Strongest: the threat model, secure defaults, release integrity and gates (CodeQL and Trivy required; a chaos
gate). Weakest: build-time bug-pattern analysis (PW.6), written roles (PO.2), and the open findings backlog
(PW.7, RV.1).

## 3. Items for EventConductor

Numbers in brackets refer to the canonical top 10.

| # | P | Item | Owner | Acceptance |
|---|---|---|---|---|
| E1 ✅ | P0 | Top-level `permissions:` in `codeql.yml`, `publish-intellij-plugin.yml`, `publish-vscode-plugin.yml`, `publish-benchmark-image.yml`, with job-level grants only where needed [3] | us | Every workflow has a top-level block; a CI check (`zizmor`/`actionlint` or a script) fails otherwise |
| E2 | P0 | Triage the open secret-scanning alerts: revoke and rotate if they are real, then close [2] | owner | 0 open secret-scanning alerts |
| E3 | P0 | Code-scanning backlog: CodeQL high fixed or dismissed with a reason; Scorecard findings fixed or in an accepted list [4] | us | 0 open CodeQL ≥ high |
| E4 | P0 | Dependabot: the critical/high alerts in `modules/workflow-engine/frontend` and `doc/` fixed or recorded in a new `SECURITY-DEPENDENCIES.md` | us | File exists; no high/critical without a written reason |
| E5 ◐ | P1 | Semgrep (Java, TypeScript, Python SDK, secrets) and SpotBugs + FindSecBugs to SARIF, report-only, then gate [6] | us | Both in code scanning; gate after 4 weeks |
| E6 | P1 | Fuzzing with Jazzer: definition loading (`*.ec.yaml`, JSON, `.ec`), the expression sandbox (JEXL under the cost budget), webhook signature verification, form submission parsing [10] | us | Targets in a `fuzz` profile, nightly ≥ 10 min each, corpus in repo, crashes reported privately |
| E7 | P1 | Active DAST: ZAP API scan with the engine's OpenAPI against the series app (authenticated and anonymous), nightly on a GitHub-hosted runner [10] | us | Results triaged in `.zap/rules.tsv`; new HIGH opens a private issue |
| E8 | P1 | `SHA256SUMS` attached to the release (today only the runner jars have a `.sha256`, holding the hash without a file name, so `sha256sum -c` needs a wrapper); the post-release job runs `gh attestation verify` and `cosign verify` on what it published | us | Release fails if verification fails |
| E9 | P1 | SBOM for the IntelliJ and VS Code plugins and the Python SDK | us | Attached to their releases |
| E10 | P1 | Threat model per feature: the STRIDE section ([template](threat-model-template.md)) in design notes that touch a boundary; PR template links it [5] | us | Next security-relevant design note uses it |
| E11 | P1 | Write roles, the embargo procedure, incident response and variant analysis into the public SDL page [8] | us | Sections present |
| E12 | P2 | Supported versions: keep "latest" until users run older minors; then adopt Mateu's "previous minor, 6 months" | owner | `SECURITY.md` updated |
| E13 | P2 | Error Prone on a curated set with `-Werror`; PMD security rules | us | Build fails on the curated set |
| E14 | P1 | Quarterly adversarial round (next after the Mateu round) with its public report page | us | Report under *Quality and testing* |

## 4. Not in scope here

Fixes for vulnerabilities still under embargo are never planned in this file. They go through private advisories and are
listed here only after their advisory is published.

## 5. Progress

Status of the items above as they land (newest last).

- **2026-12-22 — E1 done.** `codeql.yml`, `publish-intellij-plugin.yml`, `publish-vscode-plugin.yml` and
  `publish-benchmark-image.yml` declare `permissions: contents: read`; `dependency-review.yml` grants
  `pull-requests: write` on its job only. New `workflow-lint.yml`: actionlint (shellcheck not enabled yet) and
  `.github/scripts/check-workflow-permissions.sh`, which fails when a workflow has no top-level block. Not a
  required check yet. Job-level `contents: write` remains only where a job attaches files to a release
  (`build-and-publish.yml`), which Scorecard reports and we accept.
- **Blocked by the plan (E2-related settings).** Secret scanning for non-provider patterns and validity checks
  cannot be enabled on this repository's plan: the API accepts the request and ignores it. Recorded as
  blocked, not done.
- **2026-12-22 — E5 report-only half.** `static-analysis.yml`: Semgrep (`p/java`, `p/owasp-top-ten`,
  `p/secrets`) on pull requests and `main`; SpotBugs 4.10.5.0 + FindSecBugs 1.14.0 over the Maven build
  (`install -DskipTests`) on `main`, weekly and on demand. Filters in `.github/spotbugs/` (security and correctness
  categories; noisy patterns excluded with reasons). SARIF to code scanning, nothing gates. **Baseline** (local
  run, same versions and filters): Semgrep **30** (mostly demo nginx configs, Dockerfiles without `USER`,
  Dependabot cool-down, doc snippets), SpotBugs + FindSecBugs **192** (largest groups: thread-safety patterns,
  servlet headers, JDBC strings built from identifiers, regex DoS). The gate on new high findings follows after
  four weeks of triage.
- **2026-12-22 — E3 (code scanning).** CodeQL: error-message exposure in the OAuth2 callback fixed (the page
  shows the error code, the audit log keeps the text); two CSRF alerts dismissed as false positives (a demo service
  and the security-disabled branch, both without any authentication); one CodeQL high still open while it is
  triaged. Scorecard: `TokenPermissions` fixed by E1, except the release jobs' `contents: write` (accepted); the
  Gradle wrapper binary is accepted (validated by `setup-gradle`). `PinnedDependencies` (image digests in
  Dockerfiles, `pip`/`npm` in workflows) and the project-level checks stay open.

