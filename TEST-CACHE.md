# Test-result cache

A pull request that changes one module should not wait for the tests of the fifty modules it does not touch. The
test-result cache lets a build skip a module whose inputs are exactly the same as in an earlier **successful** build,
and reuse that build's result. A module is either restored whole or built whole. When it is restored, it is not
compiled, its tests do not run and its coverage gate does not run.

**One rule above everything else: every release runs every test.** The cache is only for work that is not a release.

It is [Apache's Maven Build Cache Extension](https://maven.apache.org/extensions/maven-build-cache-extension/)
1.3.0, pinned in `.mvn/extensions.xml` and configured in `.mvn/maven-build-cache-config.xml`. It needs Maven 3.9.0 or
later.

## Off unless a build asks for it

The extension is loaded by every Maven build in this repository, but it is **disabled** in the build files
(`<enabled>false</enabled>`). Only a build that passes `-Dmaven.build.cache.enabled=true` uses it. Nothing else turns
it on, so forgetting a flag can never make a build skip tests:

| Build | Cache | Why |
|---|---|---|
| `mvn verify`, `mvn install`, anything typed by hand | off | nobody asked |
| `scripts/mvn-cached.sh …` (local) | on, your own cache | you asked |
| CI, pull request from a branch of this repository, first attempt | reads and stores | the point of the cache |
| CI, re-run of a pull request's job (attempt 2, 3, …) | reads only | a result that passed on a retry is never stored |
| CI, pull request labelled `no-test-cache` | off | you asked for a full run |
| CI, push to `main` | runs **everything**, stores the results | main proves every commit; pull requests reuse what main stored |
| CI, nightly on `main` (01:23 UTC) | off, and the job fails if any module came from the cache | the uncached reference |
| CI, pull request from a fork or from Dependabot | off | they never read or write a cache others use |
| Releases (`build-and-publish.yml`) and every publishing workflow | off: passes `-Dmaven.build.cache.enabled=false`, and the release fails if any module came from the cache | the rule above |

Only the **Build & test** job uses the cache. The other jobs (the JPA, Mongo, distributed and browser suites, the
examples) build their modules with `-DskipTests` and run their own suites without it.

## What is in a module's key

A module is restored only when all of these are the same as in the stored build:

- its sources, test sources and resources (every file of the module except `target/`, `node_modules/` and IDE files);
- its **effective pom**: dependency versions, plugin versions and configuration, active profiles and properties
  (including `jacoco.line.minimum`, so a raised coverage floor runs the module again);
- the keys of the modules of this repository that it depends on, so a change in `shared` runs everything that uses
  `shared` again;
- the project version;
- the extra files the module declares with `maven.build.cache.input.N` in its pom, for tests that read files outside
  the module. For example, `workflow-maven-plugin` declares `doc/public`, `doc/src/content/docs`,
  `plugins/eventconductor/skills` and the connector pack, and `connectors` declares the connector guide.

JDK, OS, architecture and Maven version are not in the extension's key. The cache *location* is partitioned by them
instead (`scripts/mvn-cached.sh` prints the partition), so builds that differ in any of them never share entries.

Some test parameters change what a test run proves. A cached result is reused only when they match: `-Dtest`,
`-Dgroups`, `-DexcludedGroups`, `testFailureIgnore`, `rerunFailingTestsCount`, and the skip flags of surefire,
failsafe and JaCoCo. A result stored by a build that skipped tests or coverage (`-DskipTests`, `-Djacoco.skip=true`) is
never reused by a build that runs them.

## What is never cached

These modules set `<maven.build.cache.enabled>false</maven.build.cache.enabled>` in their pom and always build and test:

- modules whose tests start containers (Testcontainers): `workflow-engine`, `forms-engine`, `rule-engine`,
  `process-index`, `integration-credentials`, `integration-polling`. An image tag can point to new bytes without any
  file here changing;
- modules whose tests read the repository root, start external processes or drive a browser: `workflow-engine` (doc/,
  plugins/), `workflow-e2e` (containers, the Python worker SDK), `workflow-ui-e2e`, `workflow-dist-e2e`,
  `workflow-benchmark`.

A new test that starts a container or reads a file outside its module must do the same: declare the files with
`maven.build.cache.input.N`, or put its module on this list. The nightly is there to catch the cases nobody noticed.

**Not done, on purpose: keying the container modules.** They could be made cacheable by putting each image's digest
(resolved at build time, not its tag) and every repository file their tests read into their key. It was weighed and
deferred: of the last 50 merged PRs only 7 touched nothing but non-engine modules, so the saving would be small next
to the risk of a key that misses an input. Revisit it if that share grows; the rule above (all tests, uncached, for a
release) does not change either way.

## Use it locally

```bash
scripts/mvn-cached.sh verify                    # like mvn verify; unchanged modules are restored
scripts/mvn-cached.sh -pl modules/shared -am verify
mvn verify                                      # everything, no cache (always available)
```

The local cache lives in `~/.m2/build-cache/eventconductor/<partition>/`. Set `TEST_CACHE_DIR` to put it elsewhere.

**Run everything:** use plain `mvn …`, or pass `-Dmaven.build.cache.skipCache=true` to `scripts/mvn-cached.sh` (it then
builds everything and still stores the results).

**Clear it:** `rm -rf ~/.m2/build-cache/eventconductor`. On CI, label the pull request `no-test-cache` for a full run.
The shared store on a CI VM is cleared on the VM: `ci-build-cache clear`, from the ci-runners repository.

## Did this result come from the cache?

- **In CI**, the Build & test job summary has a "Test-result cache" line: off, or on with the reason. When it is on, it
  is followed by "Restored from the test-result cache: N module(s)" and the list of modules, each with the checksum
  of the stored build. A module on that list did not run its tests in this build.
- **In the Maven log**, a restored module prints
  `Found cached build, restoring <groupId:artifactId> from cache by checksum <sha>`, and then
  `Skipping plugin execution (cached): …` for every goal it did not run. A module that was built prints its usual
  `Tests run: …` lines.
- **Locally**, `scripts/mvn-cached.sh` prints the same list at the end.

**When the nightly fails something a pull request had as passed:** the nightly runs everything without the cache, so
its result is the reference. Open the job summary of the pull request's Build & test run. If the failing module is on
its "Restored from the test-result cache" list, the pull request reused a result stored by an earlier build with the
same key. Either an input is missing from the key (a test reads a file or a container the key does not cover: add it,
see above), or the test is flaky. If the module is not on the list, the pull request did run it, and the cache is not
involved.

## Where CI keeps it

On each self-hosted VM, `http://10.211.255.1:8083`, an nginx store reachable only from that VM's runners. It accepts
GET, HEAD and PUT, and refuses DELETE. Entries unused for 14 days are evicted, and the store is capped at 15 GB
(ci-runners `build-cache.sh`). Every job also starts from an empty local directory of its own.

Pull requests from forks and from Dependabot run on GitHub-hosted runners (the `runs-on` expressions), never on the VMs.
The reason: every job on a VM runs as the same OS user, so a flag cannot stop a job from writing to the store (or to the
runner's Maven repository) directly. A Dependabot pull request runs the code of a dependency nobody has reviewed yet.
Keeping those jobs off the VMs is the only way to guarantee that they never write to a cache that others read. Every job
left on the VMs comes from a branch of this repository. GitHub-hosted runs never use the cache.

Only successful modules are stored: a module whose tests fail is not saved, and a re-run never saves.
