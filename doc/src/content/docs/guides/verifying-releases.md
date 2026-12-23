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
  (`eventconductor-<version>-maven.cdx.json`, every module's runtime dependencies) and one per image
  (`<app>-standalone-app-<version>.cdx.json`).

The images are `docker.io/miguelperezcolom/<app>-standalone-app` for `orchestrator`, `forms`, `rule`,
`projector`, `worker`, `http-worker`, `llm-worker` and `webhook-gateway`.

## Verify an image signature

```bash
VERSION=2.53.0
cosign verify "docker.io/miguelperezcolom/orchestrator-standalone-app:$VERSION" \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com \
  --certificate-identity "https://github.com/miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml@refs/tags/v$VERSION"
```

cosign prints the verified signature payload, which names the image digest. Pin that digest in your
deployment (`image: …@sha256:…`) so what runs is what was verified. A tag can be moved; a digest cannot.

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

## Use the SBOMs

```bash
gh release download "v$VERSION" --repo miguelperezcolom/eventconductor --pattern "*.cdx.json"
# e.g. scan for known vulnerabilities without pulling the image
trivy sbom "orchestrator-standalone-app-$VERSION.cdx.json"
```

The SBOMs list what was resolved when the release was built. Feed them to your dependency-tracking tool
(Dependency-Track, GUAC, …) to learn when a new advisory affects a version you run.

See also [Secure development lifecycle](/guides/secure-development-lifecycle/) and
[Secure by default](/guides/security-defaults/).
