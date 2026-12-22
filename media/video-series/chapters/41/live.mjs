// Chapter 41 (security 1) — how EventConductor is built securely. No app: two terminal scenes with real commands on the
// recorded commit. `bounds` prints the trust-boundary diagram from the SDL guide (the real file); `checks` asks GitHub
// which checks main requires before a merge (needs `gh` signed in; branch protection is readable by the repository's owner).
const SDL = 'doc/src/content/docs/guides/secure-development-lifecycle.md';

export async function run(c) {
  c.term('bounds', `sed -n '/^### Trust boundaries/,/^### Engine and REST API/p' ${SDL} | grep -v -E '^(###|\`\`\`)'`, { cwd: '.' });
  c.term('checks', `gh api repos/miguelperezcolom/eventconductor/branches/main/protection --jq '.required_status_checks.contexts[]'`, { cwd: '.' });
}
