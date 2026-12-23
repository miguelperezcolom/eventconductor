# Chapter 43 (security 3, Verifying a release)

Written and checked 2026-12-22 against the published release v2.55.0 (GitHub Release, Docker Hub image, Rekor). Every command in
`live.mjs` was run by hand first: cosign verify → exit 0, digest `sha256:65e058b9…cd7b`; gh attestation verify of the runner
jar → 2 attestations, build-and-publish.yml@refs/tags/v2.55.0; trivy sbom of the orchestrator SBOM → 0 HIGH/CRITICAL (alpine
3.24.4 + jars); the `.sha256` file → OK.

| Claim | Source |
|---|---|
| Signatures/provenance/SBOMs exist from the release after 2.52.0 ("since 2.53") | `doc/…/guides/verifying-releases.md` intro |
| GPG on Maven Central; Central refuses unsigned | same guide, last paragraph of "Verify build provenance"; `pom.xml` maven-gpg-plugin |
| cosign keyless, bound to build-and-publish.yml on a v* tag, in Rekor | same guide; `.github/workflows/build-and-publish.yml` (`cosign sign --yes`) |
| SLSA provenance for images and jars | `build-and-publish.yml` (`actions/attest-build-provenance` ×3) |
| CycloneDX SBOMs on the release (maven + one per image) | release v2.55.0 assets (`*.cdx.json`) |
| Pin the digest; a tag can move | verifying-releases.md "Verify an image signature" |
| `--signer-workflow` requires the release workflow | verifying-releases.md |
| Trivy on the SBOM without pulling | verifying-releases.md "Use the SBOMs" |
| The `.sha256` files are what the IDE plugins check | verifying-releases.md |

Note for the docs (not said in the video): the `.sha256` files hold only the hash, so `shasum -c` needs the file name added (as
`live.mjs` does); `gh attestation verify` prints its readable report only to a terminal, hence `--format json`.

Corrected 2026-12-22 (review): every terminal now runs in its own empty `mkdtemp` directory and shows exactly the command
that ran — `gh release download` carries `--repo miguelperezcolom/eventconductor`, and the checksum scene downloads both
the jar and its `.sha256` before checking. The digest scene shows the full `cosign verify … | jq` pipeline.
