# Chapter 42 (security 2, Reporting a vulnerability)

Written 2026-12-22 on main at 35a6a5e (EventConductor 2.55.0). No app: three terminal scenes (`live.mjs`), the rest are cards.
Nothing about any particular vulnerability is shown or said: the `published` scene lists identifiers, severities and dates of
advisories that are already public, filtered with `state=published` so a draft can never appear.

| Claim | Source |
|---|---|
| Report through GitHub private vulnerability reporting; not a public issue; not Discord | `SECURITY.md` "Reporting a Vulnerability" (printed); private vulnerability reporting enabled (`gh api repos/…/private-vulnerability-reporting` → `enabled: true`, 2026-12-22) |
| What to include | `SECURITY.md` "Please include" (printed) |
| 72 h acknowledgement, CVSS, 7/30/90 days, low at the next release | `SECURITY.md` (printed) |
| Fix prepared in private, released, then the advisory (with a CVE where one applies), credit unless declined | `SECURITY.md`; `doc/…/guides/secure-development-lifecycle.md` §6 Response |
| Regression test per fixed vulnerability | SDL guide §6 |
| Commit messages of a security release reveal no exploit; advisories without exploit recipes | the embargo procedure written down in `design/secure-development-lifecycle.md` (same PR); practised in 2.54.0 and 2.55.0 |
| CVE requested for published advisories | the same procedure; GitHub "Request CVE" on each published advisory |
| Only the latest release is supported | `SECURITY.md` "Supported Versions" |
| Advisories listed on the Security tab; Dependabot alerts | GitHub repository advisories (public once published) |

Re-record if `SECURITY.md` changes the targets or the supported-versions policy.
