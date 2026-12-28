---
title: Integration over Apache Camel (coming from Camel or MuleSoft)
description: Any Apache Camel endpoint — SFTP, JMS, AMQP, MQTT, SOAP, IMAP and 300 more — as a task of an EventConductor process, with retries, branching and compensation on top.
---

**Apache Camel** connects to almost anything; **MuleSoft** (Salesforce's iPaaS) does the same as a
product. What neither gives you is a *durable process* around the messages: state that survives a
restart, retries per step, compensation, human tasks, versioning of running instances. EventConductor
is that process, and with the opt-in **`worker-camel`** module every Camel endpoint becomes a task an
ordinary `ACTION` step runs; with **`trigger-camel`** every Camel consumer can start or feed a process.
Camel runs inside these modules; the engine does not change.

## What maps to what

Most of Camel's enterprise integration patterns are already steps:

| Camel / MuleSoft | EventConductor |
|---|---|
| Content-based router, choice | `CHOICE`, `preconditionExpression` |
| Splitter / aggregator, scatter-gather | `forEach`, `FORK` / `JOIN` |
| Request-reply, correlation | `WAIT_FOR_MESSAGE`, `REPLY` |
| Idempotent consumer | inbound event receipts |
| Dead letter channel, redelivery | step `retries`, incidents |
| HTTP, Kafka, webhooks | `HTTP_CALL`, triggers, `webhook-gateway` |
| **Any other endpoint** (SFTP, JMS, AMQP, MQTT, SOAP, …) | **`worker-camel`: `camel-<name>@1` tasks** |
| **Any consumer** (`from(uri)`) starting or feeding a flow | **`trigger-camel`: Camel triggers** |

## Endpoints as tasks

Add the module and the Camel components you need (Camel's own artifacts, version from the
`camel-bom` matching the module — 4.22.x):

```xml
<dependency>
  <groupId>io.mateu.workflow</groupId>
  <artifactId>worker-camel</artifactId>
</dependency>
<dependency>
  <groupId>org.apache.camel</groupId>
  <artifactId>camel-sftp</artifactId>
</dependency>
```

Each endpoint under `workflow.camel.endpoints` is served as task **`camel-<name>@1`** on topic `camel`:

```yaml
workflow:
  camel:
    endpoints:
      partner-upload:
        uri: "sftp://files.partner.com/inbox?username=acme&password=${PARTNER_SFTP_PASSWORD}"
        body: invoiceCsv                 # the variable sent as the body
        format: text
        headers:
          CamelFileName: "invoice-${invoiceId}.csv"
      price-check:
        uri: "direct:pricing"            # a route of your own (a RouteBuilder bean)
        exchange: in-out                 # wait for the reply
        headers: { sku: "${sku}", quantity: "${quantity}" }
        result: price                    # the reply lands in this variable
        timeout: 10s
```

```yaml
- id: quote
  type: ACTION
  task: camel-price-check@1
  topic: camel
  retries: 3
```

| Key | Meaning |
|---|---|
| `uri` | The Camel endpoint. Fixed in configuration — a process never chooses where a message goes, and secrets come from placeholders, never from a definition. |
| `exchange` | `in-only` (default): send and go on. `in-out`: wait for the reply. |
| `body` | The variable sent as the body. Absent: every variable of the task, as a JSON object. |
| `format` | How the body is written and the reply read — see [Payload formats](#payload-formats). Default `json`. |
| `xml-root` | With `format: xml`: the root element of the document sent; default `message`. |
| `headers` | Message headers; `${var}` takes a process variable. |
| `result` | With `in-out`: the variable the reply body lands in. |
| `timeout` | How long the send (and the reply) may take; default `30s`. Past it the attempt fails, retryable. Camel cannot call back a send that began, so the message may still go out and the retry send it twice — the failure says so; one that did not begin is never sent. Each endpoint sends at most 20 at once, on threads of its own. Give the component its own timeouts too (`connectTimeout`, `soTimeout`…), shorter than this one: they free the thread. |
| `rate` | At most this many sends per period — `20/s`, `100/m`, `1000/h` — spaced evenly. Excess sends wait their turn; one whose turn is further away than `timeout` fails, retryable (the step's backoff then spreads the load). Per worker instance: with three worker pods the endpoint sees up to three times the rate. |

The step's outputs are `camelMessageId` and, with `in-out`, the `result` variable.

**Your own routes.** Every `RouteBuilder` bean of the application is added to the worker's Camel, so
`uri: direct:pricing` runs a route you wrote — enrichment, a SOAP call with its marshalling, a
multi-endpoint flow. If the application already has a `CamelContext` bean, that one is used.

**Failures.** A missing variable or a body that cannot be written fails the step at once, without
spending its retries. Whatever the endpoint throws — connection refused, a broker down, an exception in
your route — and a reply that does not arrive within `timeout` is retryable: the step's `retries` and
backoff apply, then it becomes an incident.

**Startup checks.** An endpoint whose component is not on the classpath (`sftp:` without `camel-sftp`),
a malformed URI, `result` without `in-out` or a bad name fail the application's startup, not the first
process. Without endpoints the module starts no Camel at all; `workflow.camel.enabled=false` leaves it
out.

## Camel consumers as starting sources

With the opt-in **`trigger-camel`** module, each trigger under `workflow.camel.triggers` is a Camel route
`from(uri)` whose messages are handed to the engine as domain events — the same ingest Kafka, REST, MCP
and file drops use. Definitions react with their ordinary `triggers:` block: start a process, or feed a
running one waiting on `WAIT_FOR_MESSAGE`.

```yaml
workflow:
  camel:
    triggers:
      partner-orders:
        from: "jms:queue:orders?transacted=true"
        destination: partner-orders     # what the definitions' triggers listen on
        type: partner.order.received    # default eventconductor.camel.message
        id-header: orderRef             # the event id; default below
        key-header: customerId          # optional
        format: json                    # json (default) | text | xml | csv
```

```yaml
triggers:
  - id: partner-order
    destination: partner-orders
    type: partner.order.received
    filter: "data.body.amount > 0"
    businessKey: "order-${data.body.orderId}"
    variables:
      orderId: "${data.body.orderId}"
      channel: "${data.headers.channel}"
```

The event's `data` is `{ trigger, body, headers }`: the body read in the trigger's `format` (see below), and
the message's text, number and boolean headers. A body that does not read in its format is refused, like
any other failure: it is left to the consumer (`moveFailed`, the broker's dead-letter queue).

**Exactly once.** The event's source is `camel://<name>` and its id the `id-header`'s value; without
one, Camel's message id (a JMS message id) — except for the file components (`file`, `ftp`, `sftp`),
whose message id changes on every poll: there the id is `<name>:<length>:<modified>`, so the same file
seen again is a duplicate and a replaced one is new. The engine's receipts drop duplicates.

**Nothing is acknowledged before the engine has it.** The route hands the message over synchronously; if
the engine refuses or is unreachable, the exception goes back to Camel's consumer: a transacted or
client-acknowledged JMS message is redelivered, a file stays in place (or goes to `moveFailed`). With
JMS, use `transacted=true` or `acknowledgementModeName=CLIENT_ACKNOWLEDGE` — the default auto-acknowledge
would lose a message the engine could not take.

**Where it runs.** Where the engine runs, like file drops. In a deployment with several engine pods a
polling consumer (`file`, `sftp`, `imap`) runs in each of them; the receipts drop the duplicates, and a
claiming option of the component (`move`, `preMove`, an idempotent repository) keeps pods from reading
the same file twice. Startup fails on a consumer whose component is missing. Without triggers nothing is
started; the routes are added and their consumers start once the application is ready, with its definitions
imported (an application that never gets there, because a `CommandLineRunner` does not return, consumes nothing);
`workflow.schedulers.background=false` adds the routes without starting them.

**A broker that is down at that moment.** The context's route controller decides, as for your own routes. With
Camel's ordinary one, a consumer that cannot start fails the application. With the supervising one
(`camel.getRouteController().supervising()`, or `camel.routecontroller.enabled=true` with Camel's Spring Boot
starter), it is started again with the back-off and the limits you gave it, and the other triggers start.

## Payload formats

Endpoints (`format`, for the body sent and the reply) and triggers (`format`, for the body received)
share four formats. A variable that already holds text is sent as it is — except, with `xml` and `csv`,
text that is JSON: process variables travel as text, so a list kept as JSON is converted.

| `format` | Sending a variable | Reading a body |
|---|---|---|
| `json` (default) | objects and arrays as JSON | a JSON object or array is parsed; anything else stays text |
| `text` | as text | as text |
| `xml` | an object as a document with root `xml-root` | a document into an object; repeated elements become a list; values are text |
| `csv` | a list of objects (or one object) as CSV with a header row | a CSV with a header row into a list of objects; values are text |

```yaml
workflow:
  camel:
    endpoints:
      partner-orders-file:
        uri: "sftp://files.partner.com/out?username=acme&password=${PARTNER_SFTP_PASSWORD}"
        body: bigOrders                  # [{id: 1, customer: Smith}, ...]
        format: csv
        headers: { CamelFileName: "orders-${day}.csv" }
      legacy-price:
        uri: "direct:legacy-soap"
        exchange: in-out
        body: request
        format: xml
        xml-root: priceRequest
        result: price
```

XML is read with DTDs and external entities off: a partner's document cannot make the worker read
files or call URLs (XXE). A body that cannot be written in its format, or a reply that cannot be read,
fails the step without retrying (`BAD_BODY`, `BAD_REPLY`) — it is a configuration or partner problem a
retry does not fix. Mappings beyond this (renaming fields, EDI, fixed-width) belong in a route of your
own: Camel's data formats inside a `direct:` route the endpoint calls.

## A complete example: an order across partners

A saga over three Camel endpoints. The warehouse answers a reservation (request-reply over JMS); the
invoice goes to the partner's SFTP as CSV; if the partner cannot take it, the engine releases the
reservation — the compensation sends the reservation the warehouse replied — and the process ends
`COMPENSATED`. Nothing in the definition is Camel: swap SFTP for AS2 or JMS for AMQP in configuration.

```yaml
workflow:
  camel:
    endpoints:
      reserve-stock:
        uri: "jms:queue:warehouse.reserve?requestTimeout=10000"
        exchange: in-out
        body: items
        result: reservation
      deliver-invoice:
        uri: "sftp://files.partner.com/invoices?username=acme&password=${PARTNER_SFTP_PASSWORD}"
        body: items
        format: csv
        headers: { CamelFileName: "invoice-${orderId}.csv" }
        rate: 30/m
      release-stock:
        uri: "jms:queue:warehouse.release"
        body: reservation
```

```yaml
id: order-across-partners
steps:
  - { id: start, type: START, name: Order received }
  - id: reserve
    type: ACTION
    name: Reserve stock at the warehouse
    task: camel-reserve-stock@1
    compensable: true
    compensationStepId: release
    preconditionStepId: start
  - id: invoice
    type: ACTION
    name: Deliver the invoice to the partner
    task: camel-deliver-invoice@1
    retries: 3
    preconditionStepId: reserve
  - { id: end, type: END, name: Order placed, preconditionStepId: invoice }
  - { id: release, type: ACTION, name: Release the stock, task: camel-release-stock@1 }
```

This flow runs in the repository's end-to-end suite (`CamelOrderSagaE2eTest`), with `direct:` routes
standing in for the broker and the SFTP server.

## Coming from MuleSoft

| MuleSoft (Anypoint) | EventConductor |
|---|---|
| Flow / sub-flow | Definition / `PROCESS` step (a child process) |
| Connector operation | `camel-<name>@1` task (`worker-camel`), `HTTP_CALL`, or any worker |
| Listener / scheduler source (JMS, SFTP, Anypoint MQ…) | Camel trigger (`trigger-camel`), `schedules`, Kafka/webhook triggers |
| Choice, scatter-gather, for-each, until-successful | `CHOICE`, `FORK`/`JOIN`, `forEach`, step `retries` |
| Error handler, on-error-propagate / continue | retries, incidents, compensation, `onIterationFailure` |
| Transactions across systems | sagas: `compensable` steps and their compensations |
| DataWeave | `xml`/`csv`/`json` formats here; anything richer in a route of your own or a worker |
| Object store, VM queues | process variables; the engine's outbox |
| API Manager, Exchange, policies | out of scope — put a gateway in front of `/workflow/api` |
| CloudHub runtime | the engine and workers as Spring Boot apps, or the Helm chart |

The difference that matters: a Mule flow is a thread with a message; when the runtime restarts in the
middle, what was in flight is the error handler's problem. Here every step is persisted, so an order
halfway through survives a restart, retries per step, waits days for a person if it must, and is
undone step by step when it cannot finish.

## Where it runs

Like any worker: in the engine's pod (embedded mode, `worker-embedded`) or in a worker deployment
listening on the `camel` topic (`worker-kafka`) — where the network access to partners usually is.

## What stays out

- **Row-by-row pipelines.** Each step is persisted; a message per row of a million-row file is the wrong
  shape. Move the file (`camel-…` or [`worker-files`](/guides/batch-data-automation/)) and process it
  in bulk.
- **Message routing at thousands per second** with no business state: that is Camel's or Kafka's job
  on their own. Use EventConductor for the business transaction around it.
- **API management** (portal, policies, monetisation): a different product.
