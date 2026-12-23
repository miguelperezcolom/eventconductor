---
title: Starting a Workflow from a Webhook
description: The webhook gateway — GitHub or any HMAC-signed sender — verifies each delivery, turns it into a CloudEvent and publishes it on a destination, where event triggers start workflows. The engine never learns what a webhook is.
---

A webhook is a domain event that arrives over HTTP, signed by its sender. The **webhook gateway** turns it into the same thing every other domain event is to the engine — a [CloudEvent on a destination](/guides/domain-event-triggers/) — so an [event trigger](/guides/domain-event-triggers/#event-triggers) starts the workflow, an [`onEvent` wait](/guides/domain-event-triggers/#waiting-for-a-domain-event) picks it up, each delivery is used once, and the engine holds no endpoint exposed to the internet and no sender's secret.

```
GitHub ──POST /webhooks/github──▶ webhook-gateway ──CloudEvent──▶ topic github-events ──▶ engine: triggers, onEvent
                                  (signature, mapping)             (or POST /workflow/api/events/github)
```

## The gateway

`webhook-gateway-standalone-app` (image `webhook-gateway-standalone-app`) exposes `POST /webhooks/{endpoint}` for every endpoint it is configured with. Each endpoint names its **provider** (how the delivery is read), its **destination** and its **secret**:

```yaml
workflow:
  webhooks:
    transport: kafka                         # or rest, see below
    endpoints:
      github:                                # POST /webhooks/github
        provider: github
        destination: github                  # a logical destination, mapped to its topic below
        secret: ${GITHUB_WEBHOOK_SECRET}     # the secret given to GitHub
      partner:                               # POST /webhooks/partner
        provider: generic
        destination: partner-events
        secret: ${PARTNER_WEBHOOK_SECRET}    # optional: HMAC-SHA256 of the body, hex, in X-Signature-256
        type: com.partner.order.changed      # fixed type; with a secret, a CE-Type header cannot override it
  events:
    destinations:
      github: { topic: github-events }       # the same keys the engine uses
      partner-events: { topic: partner-events }
```

As environment variables: `WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_PROVIDER=github`, `WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_DESTINATION=github`, `WORKFLOW_WEBHOOKS_ENDPOINTS_GITHUB_SECRET=…`, `WORKFLOW_EVENTS_DESTINATIONS_GITHUB_TOPIC=github-events`. An environment variable name cannot hold a `-`, so a destination or endpoint configured this way is named without one (`github`, `partnerorders`); a hyphenated name (`partner-events`) goes in YAML or `SPRING_APPLICATION_JSON`.

The answer is **202** with the event's id, type and destination once the event is on the topic (or accepted by the engine); **401** for a missing or bad signature; **404** for an endpoint that does not exist; **400** for a delivery the provider cannot read; **5xx** when it could not be published — the sender may redeliver, and because a signed delivery's CloudEvents id is the digest of what was signed, a redelivery — or a captured delivery sent again by someone else — is the same event to the engine and is used once.

### GitHub

| GitHub | CloudEvent |
|---|---|
| `X-Hub-Signature-256` | verified: `sha256=` + HMAC-SHA256 of the body under the endpoint's `secret`, which is required |
| the body's SHA-256 | `id` — a redelivery, which carries the same body, is the same event (earlier releases used `X-GitHub-Delivery`, a header the signature does not cover) |
| `X-GitHub-Delivery` | extension `githubdelivery`, for tracing a delivery back to GitHub's log; it identifies nothing |
| `X-GitHub-Event` + the payload's `action` | `type`: `<typePrefix><event>[.<action>]` — `com.github.push`, `com.github.pull_request.opened`, `com.github.issues.closed` (`typePrefix` defaults to `com.github.`) |
| `repository.full_name` | `subject`, and the record key — the default correlation key of an `onEvent` wait |
| the body | `data` (`application/json`) |
| | `source`: the endpoint's `source`, default its name; extensions `githubevent`, `githubaction`, `repository`, `sender` |

In GitHub: repository (or organization) → Settings → Webhooks → Add webhook: Payload URL `https://<gateway>/webhooks/github`, Content type `application/json`, the secret, and the events. GitHub's `ping` arrives as `com.github.ping`.

### Any sender

The `generic` provider reads the attributes from headers the endpoint names — CloudEvents' own binary headers by default — or from its configuration:

| Setting | Default | Meaning |
|---|---|---|
| `secret` | — | When set, `signatureHeader` must carry the hex HMAC-SHA256 of the body (`sha256=` prefix tolerated); without one, the endpoint accepts what it is sent — keep it behind something that checks |
| `signatureHeader` | `X-Signature-256` | |
| `typeHeader` / `type` | `CE-Type` / — | The type from the header, else the fixed one; one of the two is needed. On an endpoint with a `secret`, a fixed `type` always wins: the header is ignored |
| `idHeader` | `CE-Id` | **Without a `secret`:** the id from the header, else a random UUID — then every delivery is a new event. **With a `secret`:** the id is the SHA-256 of what was signed, and the header's value is only kept as the extension `deliveryid` |
| `subjectHeader` | `CE-Subject` | The subject, also the record key. Ignored when `subjectPointer` is set |
| `subjectPointer` | — | A JSON Pointer into the body (`/order/id`): the subject comes from the signed body and no header can change it. A body that is not JSON, or has no value there, is refused with `400` |
| `timestampHeader` | — | When set (signed endpoints), this header must carry the time of sending in Unix seconds, and the signature is the HMAC-SHA256 of `<timestamp>.<body>` — the timestamp's digits, a dot, the body's bytes. A delivery without it, or whose time is further from the gateway's clock than `timestampTolerance`, is refused with `401` |
| `timestampTolerance` | `PT5M` | How old (or how far ahead) a timestamped delivery may be |
| `source` | the endpoint's name | |

The body is the payload as it came, with its `Content-Type`.

### What the signature covers

**Only the body is signed** — for GitHub that is GitHub's own scheme, and the generic provider does the same. Headers are not: whoever holds one signed delivery can resend its body with other headers. So:

- On a **generic** endpoint with a `secret`, prefer a fixed `type`: then the event's type comes from the configuration, never from a header, and a replayed body cannot be relabelled as another kind of event (a fixed `type` on a signed endpoint ignores `CE-Type`). Without a fixed type, the type header is trusted as sent.
- The **id** of a signed delivery is the SHA-256 of what the signature covers, never a header (in earlier releases it was `X-GitHub-Delivery` / `CE-Id`, and a captured delivery resent under another id was a new event every time). A replay is therefore the same event and is used once, whatever its headers say. The other side of that: on a signed generic endpoint, two deliveries with byte-identical bodies are one event. A sender that legitimately repeats a body (a "tick", a status that returns to an earlier value) needs something that differs inside what it signs — a field in the body, or `timestampHeader`, which puts the time of sending under the signature.
- The **subject** of a generic delivery comes from `CE-Subject`, unsigned, unless `subjectPointer` names where it is in the body. Set it on a signed endpoint whose subject matters (it is the record key and the default correlation key of an `onEvent` wait).
- **GitHub's event name** (`X-GitHub-Event`) is not signed and no payload carries it, so the gateway has to trust it: whoever holds one signed delivery can resend it labelled as another event (`push` as `release`), under the same id. The engine's receipts are per trigger, so a trigger on the other type would see it once. A trigger that must not be started this way checks the shape of the payload in its `filter` (`data.pull_request != null`), and takes its `businessKey` from the body.
- **Freshness.** Being used once holds for as long as the engine remembers the event (`workflow.events.receipts.retention`, seven days by default). GitHub's scheme has no signed time, so a capture replayed after that is new again; a generic sender can close this with `timestampHeader`, after which a capture is worthless once `timestampTolerance` has passed.

A generic sender signing with a timestamp:

```bash
ts=$(date +%s)
sig=$(printf '%s.%s' "$ts" "$body" | openssl dgst -sha256 -hmac "$SECRET" -r | cut -d' ' -f1)
curl -X POST https://<gateway>/webhooks/partner -H "X-Signature-Timestamp: $ts" -H "X-Signature-256: sha256=$sig" \
     -H 'Content-Type: application/json' --data-binary "$body"
```

with `workflow.webhooks.endpoints.partner.timestamp-header: X-Signature-Timestamp`.

**Body size.** A body over `workflow.webhooks.max-body-bytes` (default `26214400`, 25 MB — GitHub's own payload cap) is refused with `413` before it is read whole, whether the sender declares its length or streams it chunked. Lower it for senders known to post small bodies.

## Transport

- **`kafka`** (default): the event is written on the destination's topic in binary mode — `ce_*` headers, the payload as the value, the subject as the key — exactly what `PUBLISH_EVENT` writes and the engine's inbound consumer reads. Brokers: `workflow.webhooks.kafka.bootstrap-servers`, else `spring.cloud.stream.kafka.binder.brokers`, else `spring.kafka.bootstrap-servers`. Authentication and TLS come from the application's Kafka settings — `spring.kafka.security.protocol`, `spring.kafka.ssl.*`, `spring.kafka.properties.*` (e.g. `sasl.mechanism`, `sasl.jaas.config`), the binder's `configuration` map — and `workflow.webhooks.kafka.properties.*` overrides them for the gateway alone; see [Kafka client security](/reference/configuration/#kafka-client-security-sasl-tls). The send is awaited (`acks=all`), so the 202 means the broker has it.
- **`rest`**: the event is handed to the engine's `POST /workflow/api/events/{destination}` as a structured CloudEvent (`workflow.webhooks.engine.url`, `api-key`), for embedded-mode deployments without a broker, or when the gateway should hold no broker credentials. It authenticates with `X-Api-Key` only, so it targets an **embedded engine with `workflow.message-api.api-key` set**, the same value as the gateway's `workflow.webhooks.engine.api-key` (`ENGINE_API_KEY`) — not the standalone orchestrator, whose Spring Security requires HTTP Basic. Since 2.27.0 the engine's REST API (`/workflow/api/**`) refuses anonymous requests: send an `X-Api-Key` matching `workflow.message-api.api-key`, or authenticate through the application's Spring Security; only `workflow.message-api.allow-anonymous=true` opens it — see [HTTP security](/reference/configuration/#http-security). When the engine cannot be reached or refuses the event, the sender gets a generic `502` to redeliver; the engine's address and its answer are only logged.

## Starting a workflow on it

Every event the gateway publishes carries the authcontext `authtype: service_account`, `authid: webhook:<endpoint>`
— the sender whose signature it checked. List the gateway's sources in the engine's
`workflow.events.trusted-authcontext-sources` (e.g. `github`, or `webhooks/*`) for the processes it starts to run
for that identity; otherwise they run as `system`.

Nothing new on the engine's side: a trigger on the destination, in the definition or in an [`events.yaml`](/guides/domain-event-triggers/#eventsyaml-triggers-outside-the-definition), or [created from the UI](/guides/domain-event-triggers/#triggers-created-from-the-ui-the-rest-api-and-mcp).

```yaml
# events.yaml
- id: on-pull-request
  destination: github
  type: com.github.pull_request.*
  workflow: review-pull-request
  filter: "data.pull_request.draft == false"
  businessKey: "review-pull-request-${data.repository.full_name}-${data.number}"   # unique across workflows: name the workflow
  variables:
    repository: "${data.repository.full_name}"
    number: "${data.number}"
    action: "${extensions.githubaction}"
```

## Observability

- Counter `eventconductor.webhooks.received{endpoint, outcome}` — `published`, `unauthorized`, `rejected`, `unknown`, `error`. A configured endpoint is tagged with its name; every delivery to an endpoint that is not configured is counted under `endpoint="_unknown"` (outcome `unknown`), whatever URL was called, so made-up URLs cannot grow the number of series.
- The engine's side as for any event: **Workflow → Received events**, `eventconductor.events.received{destination, outcome}`.
- The standalone gateway has no login of its own: besides the webhook endpoints, which check each delivery's signature, it answers `/actuator/health`, `/actuator/info` and `/actuator/prometheus` to anyone who reaches it, so a load balancer and a metrics scraper can use them. We expose them to help; whether they stay reachable is for the application or whatever sits in front of it to decide — publish only `/webhooks/**` to the senders and keep the actuator paths on the internal network, or narrow them with `management.endpoints.web.exposure.include`.

## Embedding

The gateway is also a library, `io.mateu.workflow:webhook-gateway`: on the classpath of any Spring Boot web application it maps the endpoints (`workflow.webhooks.enabled=false` leaves them out) and publishes through Kafka when `spring-kafka` is present, or through the engine's REST with `transport: rest`. It depends on nothing of the engine.
