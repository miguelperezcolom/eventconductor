const assert = require('node:assert/strict');
const test = require('node:test');
// The step panel's view of an OpenAPI document (modules/workflow-engine/frontend/src/specCatalogue.ts): the
// operations and their fields, named as the engine's expansion (the connector generator) names them.
const { openApiCatalogue, identifier } = require('./support/componentDeps.cjs')('./specCatalogue');

const RESERVAS = {
  openapi: "3.0.3",
  info: { title: "Reservas" },
  components: {
    schemas: { Booking: { type: "object", required: ["locator"], properties: { locator: { type: "string" }, room: { type: "object" } } } },
    securitySchemes: { key: { type: "apiKey", in: "header", name: "X-Key" }, oauth: { type: "oauth2", flows: { clientCredentials: {} } } },
  },
  paths: {
    "/hotels/{hotel}/bookings": {
      parameters: [{ name: "hotel", in: "path", required: true, schema: { type: "string" } }],
      post: {
        operationId: "crearReserva", summary: "Create a booking",
        parameters: [{ name: "dry-run", in: "query", schema: { type: "boolean" } }, { name: "Authorization", in: "header" }],
        requestBody: { required: true, content: { "application/json": { schema: { type: "object", required: ["guest"],
          properties: { guest: { type: "string" }, hotel: { type: "string" }, id: { type: "string", readOnly: true } } } } } },
        responses: { "201": { content: { "application/json": { schema: { $ref: "#/components/schemas/Booking" } } } } },
      },
      get: { summary: "No id: not listed", responses: {} },
    },
  },
};

test("operations with an operationId, their inputs named like the expansion and their outputs", () => {
  const catalogue = openApiCatalogue(RESERVAS);
  assert.equal(catalogue.title, "Reservas");
  assert.deepEqual(catalogue.authTypes.sort(), ["api-key", "oauth2-client-credentials"]);
  assert.equal(catalogue.operations.length, 1);
  const op = catalogue.operations[0];
  assert.equal(op.name, "crearReserva");
  assert.equal(op.method, "POST");
  // path param, then a camel-cased query name, the Authorization header left to auth, a clashing body name prefixed
  assert.deepEqual(Object.keys(op.input), ["hotel", "dryRun", "guest", "body_hotel"]);
  assert.equal(op.input.hotel.required, true);
  assert.equal(op.input.guest.required, true);
  assert.equal(op.input.dryRun.type, "boolean");
  assert.deepEqual(Object.keys(op.output), ["locator", "room"]);
});

test("not an OpenAPI 3 document: no catalogue", () => {
  assert.equal(openApiCatalogue({ swagger: "2.0" }), null);
  assert.equal(openApiCatalogue(null), null);
});

test("identifiers follow the generator", () => {
  assert.equal(identifier("dry-run"), "dryRun");
  assert.equal(identifier("2fa"), "_2fa");
  assert.equal(identifier("ok_name"), "ok_name");
});

const { asyncApiCatalogue } = require('./support/componentDeps.cjs')('./specCatalogue');

test('an AsyncAPI 3 document lists its operations with destination, type, correlation and reply', () => {
  const doc = {
    asyncapi: '3.0.0',
    channels: {
      requests: { address: 'hotel.requests', messages: { requested: { $ref: '#/components/messages/Requested' } } },
      'hotel/replies': { 'x-eventconductor-destination': 'replies', messages: { done: { name: 'com.acme.done', payload: { type: 'object' } } } },
    },
    operations: {
      ask: { action: 'send', summary: 'Ask', channel: { $ref: '#/channels/requests' },
        reply: { channel: { $ref: '#/channels/hotel~1replies' } } },
      'onReply': { action: 'receive', channel: { $ref: '#/channels/hotel~1replies' } },
    },
    components: { messages: { Requested: { name: 'com.acme.requested', correlationId: { location: '$message.payload#/requestId' },
      payload: { type: 'object', required: ['requestId'], properties: { guest: { type: 'string' }, requestId: { type: 'string' } } } } } },
  };
  const [ask, onReply] = asyncApiCatalogue(doc);
  assert.deepEqual(ask, { name: 'ask', action: 'send', destination: 'requests', type: 'com.acme.requested',
    correlation: '${data.requestId}', fields: ['requestId', 'guest'], reply: { destination: 'replies', type: 'com.acme.done' }, description: 'Ask' });
  assert.equal(onReply.destination, 'replies');
  assert.equal(onReply.type, 'com.acme.done');
});

test('an AsyncAPI 2.6 document lists operations by operationId; a channel that is no destination has none', () => {
  const [op] = asyncApiCatalogue({ asyncapi: '2.6.0', channels: { 'guest/in': { subscribe: { operationId: 'checkedIn',
    message: { messageId: 'GuestCheckedIn', correlationId: { location: '$message.header#/stay' } } } } } });
  assert.equal(op.name, 'checkedIn');
  assert.equal(op.destination, undefined);
  assert.equal(op.type, 'GuestCheckedIn');
  assert.equal(op.correlation, '${extensions.stay}');
  assert.deepEqual(asyncApiCatalogue({ openapi: '3.1.0' }), []);
});
