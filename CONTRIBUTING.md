# Contributing to EventConductor

Thanks for your interest in contributing! This document explains how to set
up the project locally, what we expect in pull requests, and how the
codebase is organized.

## Where to ask

- **A question, an idea, or "would you take a PR that does X?"** — the `#eventconductor` channel
  on the Mateu Discord: https://discord.gg/4vudTCheNc. Asking before building is welcome and usually
  cheaper for both of us than a PR that has to be turned around.
- **A bug or a feature request** — [GitHub issues](https://github.com/miguelperezcolom/eventconductor/issues).
  Discord scrolls; an issue can be tracked, referenced from a commit and closed by one.
- **A security vulnerability** — neither of the above. See [SECURITY.md](./SECURITY.md).

## Getting started

### Prerequisites

- JDK 21
- Maven 3.9+
- Docker (optional, only for the full-distributed mode with Kafka + Postgres)
- Node.js 22+ (optional, only if you want to build the `doc/` site — Astro 7 requires
  `^20.19.0 || >=22.12.0`; CI builds it with Node 24)

### Build

```bash
mvn clean install
```

This runs the full unit-test suite and produces all module jars and the
standalone app uber-jars.

### Run locally (fully embedded — no external dependencies)

```bash
cd apps/orchestrator-standalone-app
WORKFLOW_MODE=embedded WORKFLOW_PERSISTENCE=memory SECURITY_ENABLED=false mvn spring-boot:run
```

### Run locally (full distributed)

```bash
# Infrastructure only — the full file would also start the published app
# containers (the orchestrator container takes host port 8105)
docker compose -f apps/docker-compose.yml up -d postgres-db redpanda
cd apps/orchestrator-standalone-app
SECURITY_ENABLED=false mvn spring-boot:run
```

## Repository layout

See the top-level `README.md` for a complete map. Brief summary:

- `modules/` — reusable library jars (`workflow-engine`, `forms-engine`,
  `rule-engine`, `rule-runtime`, `shared`, `sample-worker`), the
  `workflow-maven-plugin` build-time validator, and the test-suite modules
  `workflow-e2e` / `workflow-dist-e2e`
- `apps/` — runnable Spring Boot standalone applications
- `demo/` — example microservices showing how to consume the libraries
- `testbench/` — minimal apps used as fixtures in tests
- `doc/` — Astro Starlight documentation site
- `charts/eventconductor` — Helm chart for Kubernetes deployment

## Coding conventions

- Java 21 with Lombok where it reduces boilerplate (entities, DTOs,
  builders). Do not Lombok-ize use cases or domain logic.
- DDD / hexagonal architecture: keep domain code in `domain/`, use cases in
  `application/usecases/`, adapters in `infra/in/*` and `infra/out/*`.
- Domain events implement `DomainEvent` and live next to the aggregate.
- Public API of a module is documented on the docs site (`doc/`). Module-level
  READMEs (currently only `workflow-maven-plugin` has one) are welcome but not
  required.
- Public APIs MUST NOT depend on Spring annotations (we want the engine to
  be embeddable in any JVM app).

## Tests

- Unit tests use JUnit 5 + AssertJ and live next to the class they cover.
- Integration tests (`*IT.java`) run via `maven-failsafe-plugin` during
  `mvn verify`.
- We aim for ≥85% line coverage on the engine modules. JaCoCo enforces this
  on every build — see `pom.xml`.

## What CI downloads from Maven

Maven Central answers `429 Too Many Requests` to GitHub's runners, which share their addresses with everybody else's.
CI therefore asks it for as little as possible, with nothing of our own to keep running:

1. **One shared local repository.** `warm-maven-cache.yml` fills `~/.m2/repository` on `main`, when a `pom.xml` changes
   and once a week, and saves it in GitHub's cache. Every other job only reads it. A pull request that changes a
   `pom.xml` starts from the latest one and downloads the difference.
   The self-hosted runners keep their own between runs instead.
2. **Google's mirror of Maven Central first**, and Central for what the mirror does not have yet, such as a release of
   an hour ago.
3. **Retries.** A 429 is waited out, up to 8 times, instead of failing the job.
4. **One download per run, not per job.** When a pull request's `pom.xml` files differ from `main`'s (a dependency
   bump, a Mateu of an hour ago), *Detect changes* downloads the difference once (`.github/scripts/maven-deps.sh`) and
   saves it as `maven-delta-v1-<hash>`; every Maven job restores it after the shared repository. GitHub lets that
   entry be read by the same pull request alone. Central answers 403 to an address it blocks: retrying does not help,
   so that one download is tried once more after three minutes and otherwise fails with a message saying so. Re-run
   it: it will most likely get another address.
5. **Our own runners** (below) restore none of this and are given no settings of their own: the Maven they install
   sends Central to the VM's caching proxy (Google's mirror first, Central paced, one download per artifact, and
   nothing more to Central once it answers 403 or 429).

Releases (`build-and-publish.yml`, the `publish-*` workflows) pass `restore: false`: they download their own
dependencies and never take them from a cache.

What to do about it:

- **A new job that runs Maven** adds `- uses: ./.github/actions/maven` after `setup-java`, and leaves `cache: maven` out:
  that one saves a copy per pull request, and those evict the shared one from the 10 GB GitHub gives a repository.
- **A new Maven profile, or an example outside the reactor**, goes in `.github/scripts/warm-maven.sh`. Forgetting it
  breaks nothing; that job downloads the rest every time.
- **A 429 again?** Look in the job's *Maven downloads* step for the cache it restored. If there is none, run
  *Warm the Maven cache* by hand from the Actions tab.
- **The mirror down or closed?** Delete its profile from `.github/actions/maven/settings.xml`. Everything else stands.

None of this touches a build on your machine.

## Self-hosted runners (temporary, 2026-12)

For now the Linux CI jobs run on self-hosted Hetzner runners, because the account's GitHub-hosted concurrency
is saturated. One repository variable switches it, with no workflow edits:

- `SELF_HOSTED` = `true`: the Linux jobs of CI (but the test-report publisher), CodeQL, Dependency review, Static analysis, Workflow lint, Python SDK and the pull-request
  build of Docs ask for `[self-hosted, hetzner]`.
- Unset (or anything else): everything is back on `ubuntu-latest`. **To switch back:**
  `gh variable delete SELF_HOSTED -R miguelperezcolom/eventconductor`.

Never self-hosted, whatever the variable says: fork pull requests, release/publish/deploy jobs (including the
Docs deploy on main), the chaos campaign (the release gate), ZAP (its container uses the host network),
Scorecard and the Maven-cache warmer.

On a self-hosted runner `.github/actions/self-hosted-setup` (a no-op elsewhere) installs Maven and gives the
runner its own Maven repository, npm/pip caches, Playwright browsers, .NET directory and Docker client config.
Each runner also has its own network namespace and /tmp, so jobs reach Docker-published ports (service
containers, Testcontainers) at `$TESTCONTAINERS_HOST_OVERRIDE` rather than localhost: the service jobs publish
on random host ports and build their URLs from both. The VM setup lives in the ci-runners repository
(`vm-tools.sh`, `runner-netns.sh`).

## Pull request checklist

Before opening a PR:

- [ ] `mvn clean verify` passes locally
- [ ] New code is covered by tests
- [ ] Public API changes are reflected in the relevant `README.md`
- [ ] `CHANGELOG.md` has a one-line entry under `[Unreleased]`
- [ ] No secrets, API keys or personal credentials in commits

## Releases

Releases are cut from `main` by creating and **publishing a GitHub Release**
(with a `vX.Y.Z` tag) — pushing a tag alone does nothing. The `Build and
publish` GitHub Actions workflow triggers on the release being published and:

1. Sets the Maven version from the release tag (`github.event.release.tag_name`).
2. Deploys the jars to Maven Central.
3. Builds and pushes the `orchestrator-standalone-app` and
   `forms-standalone-app` Docker images.

Update `CHANGELOG.md` (`[Unreleased]` → `[X.Y.Z] - YYYY-MM-DD`) before
creating the release.

## Code of conduct

By participating in this project you agree to abide by our
[Code of Conduct](./CODE_OF_CONDUCT.md).
