# AGENTS.md

Guidance for AI coding agents working in this repository. For how to build, test and contribute, read
[CONTRIBUTING.md](CONTRIBUTING.md) and [TESTING.md](TESTING.md). For what the engine does and how to write
workflows, use the skills in `.claude/skills/` (`eventconductor`, `eventconductor-run`, `eventconductor-scaffold`) and the
documentation in `doc/`.

**Tests and the test-result cache.** `mvn verify` runs every test. `scripts/mvn-cached.sh verify` skips the modules whose
inputs did not change since a successful build (see [TEST-CACHE.md](TEST-CACHE.md)). Use it to iterate, never to prove that a
release, a fix or a security change works. A test you add that starts a container or reads a file outside its module must
either declare those files (`maven.build.cache.input.N` in the module's pom) or belong to a module that is never cached.

## Security (rules for agents)

The secure development lifecycle is described for users in `SECURITY.md` and on the documentation site under **Security** (`doc/src/content/docs/guides/security.md`, `secure-development-lifecycle.md`, `security-defaults.md`). The working plan (SSDF/SAMM mapping, maturity, backlog, the
embargo procedure and the incident runbook) is in `design/secure-development-lifecycle.md`, a companion to the canonical plan in the Mateu repository (`mateu/design/secure-development-lifecycle.md`). When you change security-relevant code, follow these rules:

- **Embargo.** A vulnerability you find or fix that a released version is exposed to stays private. Do not put it in a public
  branch, PR, issue, commit message, CHANGELOG entry, design note or chat channel until its fixed release is out. Keep it in a
  local branch or the advisory's private fork, and tell the maintainer. Commit messages and PR texts describe the behaviour, never
  the attack. Advisories never contain an exploit recipe. Publishing a release, an advisory or a post is the owner's decision.
- **No names.** Never write customer names, vendor product names from private work, or personal data into this public
  repository.
- **No secrets.** Never commit credentials, tokens, keys or real `.env` files. Test fixtures use obviously fake values. Push
  protection is on: do not bypass it.
- **Closed by default.** A new setting that opens access defaults to closed and is documented on the secure-defaults page.
- **Untrusted input.** Treat every value from a browser, a definition or model, a webhook, an event or an LLM as hostile. It
  never selects a class, method, file path, URL host, shell argument or query fragment without an allow-list. Escape it for the
  context it lands in.
- **Tests for mitigations.** Every mitigation and every security fix comes with a test that fails without it. After a fix, look for
  the same bug class elsewhere (variant analysis).
- **Threat model.** A design note that adds or changes a trust boundary includes a STRIDE section (template: `design/threat-model-template.md`). The
  public SDL page's threat model is updated in the same PR.
- **CI.** Pin new actions by full commit SHA. Give every workflow a top-level `permissions:` block with the least it needs. Never
  check out or run PR code under `pull_request_target`. Self-hosted runners serve same-repository events only and never publish.

EventConductor-specific:

- **Every door goes through the same gates.** A new endpoint, MCP tool, console page or task action uses the engine API access
  rule (`EngineApiAccess`), the console/MCP rule (`ConsoleAccessInterceptor`), flow authorization and namespace isolation
  (`ProcessAccess`). An endpoint that skips them is a bug.
- **Definitions are untrusted.** Expressions run under the JEXL sandbox and its cost budget. A definition never carries a
  literal credential (`${secret:}` comes only from `workflow.http.secrets`). Interpolated URL and path values are encoded as
  one segment.
- **Sensitive values** (`sensitiveVariables`, stored credentials) never reach a log line, an exception message, an LLM or an
  MCP answer unmasked.
- **A new door gets an adversarial case** in `TESTING.md §8`.
