// Chapter 44 (security 4) — secure defaults. No app: the released 2.55.0 local runner (eventconductor-runner, from the
// GitHub Release) on two small definitions: one with a literal token in an HTTP_CALL (refused at load, exit 2) and one
// with a ${secret:…} reference sent to an absolute URL with no allowed hosts (the step fails with HTTP_FORBIDDEN_AUTH,
// before any secret is resolved).
// Rule: the command on screen is exactly the command that ran. Each terminal runs in its own fresh, empty directory
// (mkdtemp); downloading the runner and writing the definition are ordinary visible steps.
// Off camera, in the recorder's environment (render with `env -u JAVA_TOOL_OPTIONS LANG=en_US.UTF-8 LC_ALL=en_US.UTF-8`):
// no JAVA_TOOL_OPTIONS (the JVM would print "Picked up JAVA_TOOL_OPTIONS") and an English locale. live.mjs refuses to
// record if JAVA_TOOL_OPTIONS is set.
// Needs: gh (signed in), Java 21, network (example.com must resolve to a public address).
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const V = '2.55.0';
const empty = () => mkdtempSync(join(tmpdir(), 'ec-defaults-'));
const GET = `gh release download v${V} --repo miguelperezcolom/eventconductor --pattern eventconductor-runner-${V}.jar && ls`;
const def = (token) => `printf '%s\\n' 'id: partner-order' 'name: Send an order to the partner' 'steps:' '  - { id: start, type: START, name: Order received }' '  - id: send' '    type: HTTP_CALL' '    name: Send the order to the partner' '    preconditionStepId: start' '    http:' '      method: POST' '      url: https://example.com/orders' '      auth: { type: bearer, token: ${token} }' '  - { id: end, type: END, name: Sent, preconditionStepId: send }' > partner-order.ec.yaml`;
const RUN = `java -jar eventconductor-runner-${V}.jar partner-order.ec.yaml --no-input 2>&1`;

export async function run(c) {
  if (process.env.JAVA_TOOL_OPTIONS !== undefined) throw new Error('unset JAVA_TOOL_OPTIONS in the recorder environment (env -u JAVA_TOOL_OPTIONS …)');
  const env = { LANG: 'en_US.UTF-8', LC_ALL: 'en_US.UTF-8' };
  const a = empty();
  c.term('literal-get', GET, { cwd: a, env });
  c.term('literal-def', `${def('s3cr3t-pasted-here')} && cat partner-order.ec.yaml`, { cwd: a, env });
  c.term('literal-run', `${RUN}; echo "exit $?"`, { cwd: a, env });
  const b = empty();
  c.term('host-get', GET, { cwd: b, env });
  c.term('host-def', `${def('"${secret:PARTNER_TOKEN}"')} && grep 'auth:' partner-order.ec.yaml`, { cwd: b, env });
  c.term('host-run', RUN, { cwd: b, env });
}
