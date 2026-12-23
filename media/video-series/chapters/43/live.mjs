// Chapter 43 (security 3) — verifying a release, run for real against the published 2.55.0 release (GitHub Release,
// Docker Hub, Sigstore's Rekor). Needs: gh (signed in), cosign, trivy, jq, network.
// Rule: the command on screen is exactly the command that ran. Each terminal runs in its own fresh, empty directory
// (mkdtemp), so every download is part of the command shown.
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const V = '2.55.0';
const REPO = 'miguelperezcolom/eventconductor';
const ID = `https://github.com/${REPO}/.github/workflows/build-and-publish.yml@refs/tags/v${V}`;
const IMG = `docker.io/miguelperezcolom/orchestrator-standalone-app:${V}`;
const COSIGN = `cosign verify ${IMG} --certificate-oidc-issuer https://token.actions.githubusercontent.com --certificate-identity ${ID}`;
const empty = () => mkdtempSync(join(tmpdir(), 'ec-verify-'));

export async function run(c) {
  // cosign prints its checks on stderr and the verified payload (JSON) on stdout: first the checks, then the digest.
  c.term('cosign', `${COSIGN} 2>&1 >/dev/null`, { cwd: empty() });
  c.term('digest', `${COSIGN} 2>/dev/null | jq -r '.[0].critical.image["docker-manifest-digest"]'`, { cwd: empty() });
  // gh attestation's human-readable report is written only to a terminal; --format json + jq prints the verified facts.
  c.term('provenance', `gh release download v${V} --repo ${REPO} --pattern "eventconductor-runner-${V}.jar" && gh attestation verify eventconductor-runner-${V}.jar --repo ${REPO} --signer-workflow ${REPO}/.github/workflows/build-and-publish.yml --format json | jq -r '.[0].verificationResult | .signature.certificate.sourceRepositoryRef, .signature.certificate.buildSignerURI, .statement.predicateType'`,
    { cwd: empty() });
  c.term('sbom', `gh release download v${V} --repo ${REPO} --pattern "orchestrator-standalone-app-${V}.cdx.json" && trivy sbom --quiet --severity HIGH,CRITICAL --format table orchestrator-standalone-app-${V}.cdx.json`,
    { cwd: empty() });
  // The .sha256 holds only the hash, so it is paired with the file name before shasum -c.
  c.term('sum', `gh release download v${V} --repo ${REPO} --pattern "eventconductor-runner-${V}.jar" --pattern "eventconductor-runner-${V}.jar.sha256" && echo "$(cat eventconductor-runner-${V}.jar.sha256)  eventconductor-runner-${V}.jar" | shasum -a 256 -c`,
    { cwd: empty() });
}
