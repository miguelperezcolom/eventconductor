---
title: Verifying a release
description: Check that an EventConductor image or jar was built by the project's release workflow — cosign signatures, SLSA build provenance and the CycloneDX SBOMs attached to each release.
---

<div style="max-width: 860px; margin: 1.5rem 0;">
  <iframe src="https://www.youtube-nocookie.com/embed/UjK-QYvmK8o" title="EventConductor 26 · Verifying a release: signatures, SBOMs, provenance" loading="lazy" allow="accelerometer; autoplay; clipboard-write; encrypted-media; gyroscope; picture-in-picture; web-share" allowfullscreen style="width: 100%; aspect-ratio: 16 / 9; border: 0; display: block; border-radius: 12px;"></iframe>
  <p style="font-size: 0.9em; margin-top: 0.5rem;"><em>EventConductor deep dives</em> · 26 (1:49) · English, with English and Spanish subtitles</p>
</div>

From the release after 2.52.0, every EventConductor release ships with three things you can check
before running it:

- **Signed images.** Each Docker image is signed with [cosign](https://docs.sigstore.dev/) in keyless
  mode. The signature is bound to the identity of the release workflow (`build-and-publish.yml` running on a
  `v*` tag of this repository) and recorded in the public Rekor transparency log. No long-lived key exists
  that could leak.
- **Build provenance.** A [SLSA](https://slsa.dev/) build provenance attestation for every image and for the
  jars published to Maven Central and attached to the release. It states which workflow run, commit and
  tag built the artifact.
- **SBOMs.** CycloneDX SBOMs attached to the GitHub Release: one for the Maven artifacts
  (`eventconductor-<version>-maven.cdx.json`, every module's runtime dependencies) and one per image and
  platform (`<app>-standalone-app-<version>-linux-amd64.cdx.json` and `…-linux-arm64.cdx.json`; releases
  up to 2.56 have one per image, `<app>-standalone-app-<version>.cdx.json`).

The images are `docker.io/miguelperezcolom/<app>-standalone-app` for `orchestrator`, `forms`, `rule`,
`projector`, `worker`, `http-worker`, `llm-worker` and `webhook-gateway`. From 2.57 each is published for
`linux/amd64` and `linux/arm64`: the `<version>` and `latest` tags are a multi-platform index and `docker pull`
picks your machine's platform. The single-platform images are also tagged `<version>-amd64` and
`<version>-arm64`. The index and each platform image are signed and covered by the build provenance, so the
checks below pass whether you give them the tag or a platform's digest.

## Verify an image signature

```bash
VERSION=2.53.0
cosign verify "docker.io/miguelperezcolom/orchestrator-standalone-app:$VERSION" \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity "https://github.com/miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml@refs/tags/v$VERSION"
```

cosign prints the verified signature payload, which names the image digest. Pin that digest in your
deployment (`image: …@sha256:…`) so what runs is what was verified. A tag can be moved; a digest cannot.
The tag's digest is the multi-platform index; pinning it keeps every platform. To check the image of one
platform, give cosign its digest (`docker buildx imagetools inspect <image>:$VERSION` lists them).

In Kubernetes, an admission policy can enforce the same check on every pod. Sigstore's policy-controller
and Kyverno's `verifyImages` both accept the issuer and identity above.

## Verify build provenance

With the GitHub CLI:

```bash
# An image
gh attestation verify "oci://docker.io/miguelperezcolom/orchestrator-standalone-app:$VERSION" \
  --repo miguelperezcolom/eventconductor

# A jar attached to the release (the local runner, the dev engine)
gh release download "v$VERSION" --repo miguelperezcolom/eventconductor --pattern "eventconductor-runner-*.jar"
gh attestation verify "eventconductor-runner-$VERSION.jar" --repo miguelperezcolom/eventconductor

# A jar from Maven Central
curl -fsSLO "https://repo1.maven.org/maven2/io/mateu/workflow/workflow-engine/$VERSION/workflow-engine-$VERSION.jar"
gh attestation verify "workflow-engine-$VERSION.jar" --repo miguelperezcolom/eventconductor
```

Add `--signer-workflow miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml` to require that
the release workflow, and not another workflow of the repository, built the artifact.

The jars on Maven Central are also signed with the project's GPG key, as Central requires. The `.sha256` files
next to the release jars are what the IDE plugins check before they start one.

## Check the files on the release (SHA256SUMS)

From 2.57, every release carries a `SHA256SUMS` file listing the SHA-256 of each file attached to it (the jars,
their `.sha256` files and the SBOMs). It is written by the release workflow once every other file is attached.
Download it next to the files you want and check them:

```bash
gh release download "v$VERSION" --repo miguelperezcolom/eventconductor --pattern SHA256SUMS --pattern "eventconductor-runner-*"
sha256sum --check --ignore-missing SHA256SUMS
# macOS: shasum -a 256 --check --ignore-missing SHA256SUMS
```

A checksum proves the file is the one on the release; the build provenance above proves who built it.

## Use the SBOMs

```bash
gh release download "v$VERSION" --repo miguelperezcolom/eventconductor --pattern "*.cdx.json"
# e.g. scan for known vulnerabilities without pulling the image
trivy sbom "orchestrator-standalone-app-$VERSION-linux-amd64.cdx.json"
```

The SBOMs list what was resolved when the release was built. Feed them to your dependency-tracking tool
(Dependency-Track, GUAC, …) to learn when a new advisory affects a version you run.

See also [Secure development lifecycle](/guides/secure-development-lifecycle/) and
[Secure by default](/guides/security-defaults/).
