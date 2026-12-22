const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const { once } = require('node:events');
const { EngineClient, DeploymentRejected, clientCredentialsToken, forgetTokens } = require('../out/engineClient');
const { deploymentId, describeDeployment } = require('../out/deploy');
const manifest = require('../package.json');

async function server(t, handler) {
  const server = http.createServer(handler); server.listen(0, '127.0.0.1'); await once(server, 'listening');
  t.after(() => { server.closeAllConnections(); server.close(); });
  return `http://127.0.0.1:${server.address().port}`;
}
function body(req) {
  return new Promise(resolve => { const chunks = []; req.on('data', c => chunks.push(c)); req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8'))); });
}

test('a file deploys under the id it declares, else its name without the workflow suffix', () => {
  assert.equal(deploymentId('/w/reserva.ec.yaml', 'id: hotel-booking\nname: R\nsteps: []\n'), 'hotel-booking');
  assert.equal(deploymentId('/w/x.ec', '{"id":"from-json","name":"X","steps":[]}'), 'from-json');
  assert.equal(deploymentId('/w/reserva.ec.yaml', 'name: R\nsteps:\n  - id: start\n'), 'reserva');
  assert.equal(deploymentId('C:\\w\\hola mundo.workflow.yaml', 'name: X\n'), 'hola-mundo');
});

test('deploy PUTs the text as written and reads the version back', async t => {
  const seen = [];
  const url = await server(t, async (req, res) => {
    seen.push({ method: req.method, path: req.url, type: req.headers['content-type'], key: req.headers['x-api-key'], text: await body(req) });
    res.statusCode = 201; res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ id: 'hola', name: 'Hola', version: 1, previousVersion: null, created: true, changed: true, status: 'ACTIVE' }));
  });
  const result = await new EngineClient(url, { apiKey: 'deploy-key' }).deploy('hola', 'name: Hola\nsteps: []\n');
  assert.equal(result.version, 1);
  assert.deepEqual(seen[0], { method: 'PUT', path: '/workflow/api/definitions/hola', type: 'application/yaml; charset=utf-8',
    key: 'deploy-key', text: 'name: Hola\nsteps: []\n' });
  assert.match(describeDeployment(result, url), /version 1 \(new\)/);
  await assert.rejects(new EngineClient(url).deploy('../x', 'name: X'), /Invalid definition id/);
});

test('an invalid definition comes back with its problems, refusals with what to do', async t => {
  let status = 400;
  const url = await server(t, (_, res) => {
    res.statusCode = status; res.setHeader('Content-Type', 'application/problem+json');
    res.end(JSON.stringify(status === 400 ? { detail: 'invalid', problems: ['/steps/1/type: bad', '/retires: unknown'] } : { detail: 'managed by git' }));
  });
  const client = new EngineClient(url);
  await assert.rejects(client.deploy('hola', 'x'), e => e instanceof DeploymentRejected && e.problems.length === 2);
  status = 404; await assert.rejects(client.deploy('hola', 'x'), /workflow.deployment.enabled/);
  status = 401; await assert.rejects(client.deploy('hola', 'x'), /Configure Test Engine/);
  status = 409; await assert.rejects(client.deploy('hola', 'x'), /managed by git/);
});

test('OAuth2 client credentials: the token is fetched with Basic client auth, cached, and sent as a bearer', async t => {
  forgetTokens();
  const tokenRequests = [];
  const idp = await server(t, async (req, res) => {
    tokenRequests.push({ auth: req.headers.authorization, form: new URLSearchParams(await body(req)) });
    res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ access_token: `tok-${tokenRequests.length}`, expires_in: 120 }));
  });
  const seen = [];
  const engine = await server(t, (req, res) => {
    seen.push(req.headers.authorization); res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify({ id: 'hola', name: 'Hola', version: 2, previousVersion: 1, created: false, changed: true, status: 'ACTIVE' }));
  });
  const oauth2 = { tokenUri: `${idp}/token`, clientId: 'ci', clientSecret: 's3cret', scope: 'eventconductor.deploy' };
  const client = new EngineClient(engine, { oauth2 });
  await client.deploy('hola', 'name: Hola');
  await client.deploy('hola', 'name: Hola');
  assert.deepEqual(seen, ['Bearer tok-1', 'Bearer tok-1']);
  assert.equal(tokenRequests.length, 1);
  assert.equal(tokenRequests[0].auth, 'Basic ' + Buffer.from('ci:s3cret').toString('base64'));
  assert.equal(tokenRequests[0].form.get('grant_type'), 'client_credentials');
  assert.equal(tokenRequests[0].form.get('scope'), 'eventconductor.deploy');
  // Nearly expired (inside the 30 s margin): a new token.
  const later = () => Date.now() + 100_000;
  assert.equal(await clientCredentialsToken(oauth2, later), 'tok-2');
  assert.throws(() => new EngineClient('http://engine.invalid', { oauth2 }), /HTTPS/);
  await assert.rejects(clientCredentialsToken({ ...oauth2, tokenUri: 'http://idp.invalid/token' }), /HTTPS/);
});

test('the manifest offers Deploy to Engine beside Run Workflow', () => {
  assert.ok(manifest.contributes.commands.some(c => c.command === 'eventconductor.deployWorkflow'));
  for (const menu of ['explorer/context', 'editor/title']) {
    const run = manifest.contributes.menus[menu].find(m => m.command === 'eventconductor.runWorkflow');
    const deploy = manifest.contributes.menus[menu].find(m => m.command === 'eventconductor.deployWorkflow');
    assert.ok(deploy, menu); assert.equal(deploy.when, run.when);
  }
});
