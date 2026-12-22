// Chapter 43 (security 3) — verifying a release, run for real against the published 2.55.0 release (GitHub Release,
// Docker Hub, Sigstore's Rekor). Needs: gh (signed in), cosign, trivy, jq, network. Each command downloads into a fresh
// temporary directory; the command shown is the one that ran there.
const V = '2.55.0';
const ID = `https://github.com/miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml@refs/tags/v${V}`;
const IMG = `docker.io/miguelperezcolom/orchestrator-standalone-app:${V}`;
const TMP = 'cd "$(mktemp -d)" && ';

export async function run(c) {
  // cosign prints its checks on stderr and the verified payload (JSON) on stdout: the checks, then the digest from the payload.
  c.term('cosign', `${TMP}cosign verify ${IMG} --certificate-oidc-issuer https://token.actions.githubusercontent.com --certificate-identity ${ID} 2>&1 >/dev/null`,
    { cwd: '.', show: `cosign verify ${IMG} --certificate-oidc-issuer https://token.actions.githubusercontent.com --certificate-identity ${ID}` });
  c.term('digest', `cosign verify ${IMG} --certificate-oidc-issuer https://token.actions.githubusercontent.com --certificate-identity ${ID} 2>/dev/null | jq -r '.[0].critical.image["docker-manifest-digest"]'`,
    { cwd: '.', show: `cosign verify … | jq -r '.[0].critical.image["docker-manifest-digest"]'` });
  // gh attestation's human-readable report is written only to a terminal; --format json + jq prints the same verified facts.
  c.term('provenance', `${TMP}gh release download v${V} --repo miguelperezcolom/eventconductor --pattern "eventconductor-runner-${V}.jar" && gh attestation verify eventconductor-runner-${V}.jar --repo miguelperezcolom/eventconductor --signer-workflow miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml --format json | jq -r '.[0].verificationResult | "verified: \\(.signature.certificate.sourceRepositoryURI)", "tag:      \\(.signature.certificate.sourceRepositoryRef)", "workflow: \\(.signature.certificate.buildSignerURI)", "predicate: \\(.statement.predicateType)"'`,
    { cwd: '.', show: `gh release download v${V} --pattern "eventconductor-runner-${V}.jar" && gh attestation verify eventconductor-runner-${V}.jar --repo miguelperezcolom/eventconductor --signer-workflow miguelperezcolom/eventconductor/.github/workflows/build-and-publish.yml --format json | jq …` });
  c.term('sbom', `${TMP}gh release download v${V} --repo miguelperezcolom/eventconductor --pattern "orchestrator-standalone-app-${V}.cdx.json" && trivy sbom --quiet --severity HIGH,CRITICAL orchestrator-standalone-app-${V}.cdx.json | sed -n '/Report Summary/,$p'`,
    { cwd: '.', show: `gh release download v${V} --pattern "orchestrator-standalone-app-${V}.cdx.json" && trivy sbom --severity HIGH,CRITICAL orchestrator-standalone-app-${V}.cdx.json` });
  c.term('sum', `${TMP}gh release download v${V} --repo miguelperezcolom/eventconductor --pattern "eventconductor-runner-${V}.jar*" && echo "$(cat eventconductor-runner-${V}.jar.sha256)  eventconductor-runner-${V}.jar" | shasum -a 256 -c`,
    { cwd: '.', show: `echo "$(cat eventconductor-runner-${V}.jar.sha256)  eventconductor-runner-${V}.jar" | shasum -a 256 -c` });
}
