// Chapter 40 (deep dive 23) — how EventConductor is tested. No app: the two terminal scenes show one real run of one chaos
// cell on the recorded commit (scripts/chaos/run.sh --cell embedded-postgres --seed 2312 --duration 3). That run takes
// minutes and builds five images, so it was run once before filming; its console output (image ids trimmed) is
// chaos-run.log and its report is embedded-postgres-s2312.json, both kept next to this file.
const RUN = 'scripts/chaos/run.sh --cell embedded-postgres --seed 2312 --duration 3';
const REPORT = 'modules/workflow-chaos/reports/embedded-postgres-s2312.json';
const HERE = 'media/video-series/chapters/40';

export async function run(c) {
  c.term('run-cell', `cat ${HERE}/chaos-run.log`, { cwd: '.', show: RUN });
  c.term('run-verdict', `jq -r '.faultLog[] | "\\(.t)s  \\(.kind)  \\(.detail)"' ${HERE}/embedded-postgres-s2312.json; jq -c '{verdict, submitted, acknowledged, failures: (.failures|length)}' ${HERE}/embedded-postgres-s2312.json`,
    { cwd: '.', show: `jq -r '.faultLog[] | "\\(.t)s  \\(.kind)  \\(.detail)"' ${REPORT}; jq -c '{verdict, submitted, acknowledged, failures: (.failures|length)}' ${REPORT}` });
}
