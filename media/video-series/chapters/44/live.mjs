// Chapter 44 (security 4) — secure defaults. No app: the released 2.55.0 local runner (eventconductor-runner, from the
// GitHub Release) runs two small definitions kept next to this file, once each: one with a literal token in an HTTP_CALL
// (refused at load, exit 2) and one with a ${secret:…} reference sent to an absolute URL with no allowed hosts (the step
// fails with HTTP_FORBIDDEN_AUTH, before any secret is resolved). English messages: the JVM is started with -Duser.language=en.
// Needs: gh (signed in), Java 21, network (example.com must resolve to a public address).
const V = '2.55.0';
const HERE = 'media/video-series/chapters/44';
const RUNNER = `"$(d=$(mktemp -d) && gh release download v${V} --repo miguelperezcolom/eventconductor --pattern eventconductor-runner-${V}.jar --dir $d && echo $d)/eventconductor-runner-${V}.jar"`;
const JAVA = 'env -u JAVA_TOOL_OPTIONS java -Duser.language=en -Duser.country=US -jar';

export async function run(c) {
  c.term('literal-def', `sed -n '/- id: send/,/auth:/p' partner-order.ec.yaml`, { cwd: HERE });
  c.term('literal-run', `${JAVA} ${RUNNER} partner-order.ec.yaml --no-input 2>&1; echo "exit $?"`,
    { cwd: HERE, show: `java -jar eventconductor-runner-${V}.jar partner-order.ec.yaml --no-input; echo "exit $?"` });
  c.term('host-run', `grep 'auth:' partner-order-secret.ec.yaml; ${JAVA} ${RUNNER} partner-order-secret.ec.yaml --no-input 2>&1 | grep -v '^▶'`,
    { cwd: HERE, show: `grep 'auth:' partner-order-secret.ec.yaml; java -jar eventconductor-runner-${V}.jar partner-order-secret.ec.yaml --no-input` });
}
