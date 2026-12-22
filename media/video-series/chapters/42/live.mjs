// Chapter 42 (security 2) — reporting a vulnerability. No app: three terminal scenes on the recorded commit. The two
// SECURITY.md excerpts are anchored on its headings and sentences (not on line numbers), so an edit elsewhere in the file
// does not move them; `published` asks GitHub for the repository's PUBLISHED advisories only (state=published), so a draft
// under embargo never reaches the screen.
export async function run(c) {
  c.term('where', `sed -n '/^## Reporting a Vulnerability/,/^Please include/p' SECURITY.md | grep -v '^Please include'`, { cwd: '.' });
  c.term('targets', `sed -n '/^Please include/,/release notes unless/p' SECURITY.md`, { cwd: '.' });
  c.term('published', `gh api 'repos/miguelperezcolom/eventconductor/security-advisories?state=published&per_page=100' --jq '.[] | [.ghsa_id, .severity, .published_at[:10]] | @tsv'`, { cwd: '.' });
}
