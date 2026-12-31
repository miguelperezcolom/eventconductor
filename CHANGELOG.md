# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [2.64.0] - 2026-12-31

### Added

- **The orchestrator image can check the permissions of Modux Access, each for its own installation.** Set
  `workflow.modux-access.installation`, `.jwk-set-uri` and `.issuer`, and it serves the console of several installations without
  an application of your own. See [the configuration reference](https://eventconductor.mateu.io/reference/configuration/#people-and-permissions-from-modux-access).

## [2.63.1] - 2026-12-30

### Upgrade notes

- **Sharded fleets: give each shard consumer groups of its own.** A restart in one shard then never pauses the
  others. Follow [the steps in the sharding guide](https://eventconductor.mateu.io/guides/sharding/#consumer-groups-one-set-per-shard):
  a new group name on its own reads old messages again. Installations without shards have nothing to do.

### Fixed

- **Finding the live steps of a process stays fast on PostgreSQL with millions of finished steps.** The query always goes
  in by the process now, whatever the statistics of the table say.
- **Several nodes started at once on an empty database all start.** One of them could stop with "Unable to baseline schema
  history table" when another created the schema at that very moment. Starting it again was enough.

### Added

- **The engine warns at startup when a shard uses the default consumer groups.** The sharding guide and the example manifests
  now give each shard its own.

## [2.63.0] - 2026-12-30

### Changed

- **The engine reads the steps of a process less often.** It reads them once for each step that changes, instead of up
  to four times: 26 reads instead of 48 for the saga we measured. With Kafka and PostgreSQL on one machine, that gives about 8% more processes per second in
  sequential workflows and about 6% more in sagas. There is nothing to configure.

## [2.62.0] - 2026-12-29

### Upgrade notes

- **Sharded fleets: run the projector's backfill once every node is upgraded** if processes were started through
  the API, the console or an update-with-start. Up to 2.61.0 those starts did not place their business key, so
  a later start with the same key can still go to another shard until the backfill records it.
- **Sharded fleets: retire shards when every node is upgraded**, and in the order the sharding guide gives.
  Nodes of 2.61.0 do not move keys, and do not note when a key was last asked for.
- **Sharded fleets: with a business key, the API, the console and an update-with-start now need the placement
  database.** While it does not answer, those starts fail and create nothing (the API answers `500`). They used to start
  anyway, and could start a second process. Starts without a business key do not need it.
- **`workflow.sharding.message-routing.filter.enabled` has no effect any more.** Remove it: the engine warns at startup
  while it is there. The metric `eventconductor.messages.correlation.queries.skipped` is gone with it.

### Added

- **`workflow.sharding.retired-shards`**: the shards you have taken down for good. A business key only leaves a shard
  that is in this list. Being out of the registry is not enough: a shard that is being drained still runs what it has.

### Changed

- **A rollback that waits for one of several locks its flow takes at once keeps the ones it is given meanwhile.** If
  another definition takes the same locks one by one, the two can now wait for each other, as they already could going
  forward. Take the same locks in the same way in every definition; the step reference says how.
- **Sharding: the placement table also notes the events used by triggers whose key can be used again**, one row for each
  event. They are purged with the receipts, after `workflow.events.receipts.retention`.
- **Sharded message routing (`workflow.sharding.message-routing.enabled`) is marked experimental.** There is a case in
  which a message misses a step that the broadcast reaches. The reliability guide describes it.
- **Sharding: a start whose business key is on another shard answers `202`** with the shard, and with the process
  when the index knows it. It does not promise a process: the shard that has the key decides. An update-with-start is refused with `409` and `ON_ANOTHER_SHARD`.
- **Sharding: a command for a process that is not on this shard, and that the process index does not know, is
  refused.** It was accepted and ended in this shard's dead-letter topic. It can happen just after a process is
  created: try again in a moment.
- **The engine warns when a definition with a `LOCK` step or a `processLock` is imported in a sharded fleet**, and at
  startup. A lock excludes only the processes of its own shard. The guides say so now.

### Removed

- **The in-memory filter of waiting messages.** With several pods in a shard it discarded messages a step was
  waiting for, because each pod only knew the waits it had recorded itself.

### Fixed

- **A late rollback and the next process waited for each other for good**, when their definition takes two locks at
  once (`LOCK` steps that start together, on parallel branches). It happened when a failed process had to undo work that was reported done
  after the failure, and one of its locks was busy. Since 2.61.0. The rollback now asks for its locks as the flow does.
- **Processes that started together and take two locks at once could each get one, and wait for the other for good**,
  in memory mode. Locks that start together are now asked for in one go, with MongoDB too: it had the same gap,
  though we have not seen it happen there.
- **Sharding: one business key could have two processes, on two shards**, when one was started through the API, the
  console or an update-with-start. Those starts now place the key in the fleet's placement store, as events and
  schedules do.
- **Sharding: a file of active shards that was empty for a moment sent starts to the wrong shard.** The last list is
  kept, with a warning, and a key already placed goes to its shard whatever the list says.
- **Placement on MariaDB and Oracle: a claim that could not be written was taken as made.** A database that takes no
  writes gave the same key to two shards. The start now fails, and can be tried again. The backfill had the same
  fault.
- **The placement, index and subscription stores guessed the wrong database when it was down at startup**, until
  the next restart.
- **Sharding: a key placed on a shard that has been retired stopped every later start with it.** When the
  definition lets the key be used again, the shard is declared retired, and the index confirms that what it started has
  ended, the key moves to an active shard. In any other case it stays, with a warning.
- **Sharding: `overlap: skip` started a second process** while the last one was still running on another shard. It
  still can when the process index is late for two occurrences, and when a shard is added while a process is running.
  The sharding guide says how to avoid it.
- **Sharding: a failed step could not be retried from another shard.** It answered that the process had no such step.
- **Sharding: an event delivered again through another shard started a second process**, if the definition lets
  its key be used again.

## [2.61.0] - 2026-12-28

### Upgrade notes

- **Kafka mode: give the rules worker the engine's `workflow.encryption.*`** if any of its rules reads a sensitive variable. Without the key, that rule fails its step and says which key is missing. A rule that reads none works as before.
- **Kafka mode, node by node, with signed messages (`workflow.security.inbound: enforce`) and namespaces or flow authorization on: retry child processes once every node is upgraded.** A node of 2.60.0 does not know the `caller` that a retry, a restart, a step retried or completed by hand and a retry from a step bring for a child process. It takes the signature for a wrong one, and the command goes to `dead-letter` although the request was answered `202`. With sharding, the same goes for any process of another shard. If it happens, ask again after the upgrade. No other command changes.
- **MongoDB with an encryption key, while engines of 2.60.0 and 2.61.0 run together: complete tasks only on 2.61.0.** A node of 2.60.0 opens the form of a task that 2.61.0 created with its fields empty and its checkboxes off, and submitting it sends those values to the process: a `true` that nobody touched becomes `false`. Send people to the upgraded nodes, or let them in when every node is upgraded. The other databases are not affected.
- **Before going back to 2.60.0**, besides the `WaitingForKey` events under *Changed*, see that these two are at zero:
  - *Failed processes that wait for a lock to undo what they did.* 2.60.0 gives them the lock and does nothing with it, so they stop there with everything queued behind them, and no error says so: `select count(*) from process_lock_waiter w join process_entity p on p.id = w.process_id where p.status = 'ERROR'`. On MongoDB the queue is `ec_lock_waiter`. If you have already gone back and some are stopped, upgrade again: they go on by themselves once their lock's lease is over (15 minutes by default).
  - *On MongoDB with an encryption key, open tasks that 2.61.0 created.* Complete them first, for the reason above.

### Security

- **Kafka mode: a rule read the encrypted text of a sensitive variable, not its value.** `income > 1000` was decided on `ec:enc:v1:…`, so it could approve what it should refuse. **Review the decisions of rules that read sensitive variables in Kafka mode.** The rules worker now opens them with the engine's keys: give it the same `workflow.encryption.*`. What a rule returns under the name of a variable that came encrypted, or that is listed in `eventconductor.worker.encryption.sensitive-variables`, goes back encrypted. Embedded mode was not affected.
- **What people answer in a form was stored in clear** in `form_execution_entity.values`, with an encryption key configured, and on MongoDB the variables of the task too (`ec_form_execution`). Both are now encrypted when the forms engine has a key. **What is already stored is not rewritten**: it stays in clear until its task changes. Forms engines of 2.60.0 do not open what the new version stores, while both run or if you go back: they show the answers as encrypted text and, on MongoDB, the fields of an open task empty. See *Upgrade notes*.
- **Before you remove an old encryption key, look for it in the answers too**: `form_execution_entity.variables` and `values`, or `ec_form_execution` on MongoDB. Tasks are not purged, so keep the key for as long as you keep them.
- **The process log showed the results of a rule**, also the ones the definition declares sensitive. The line now names the outputs without their values. Lines already written keep them.
- **The MCP tool `evaluateRule` wrote the facts it was given in the application's log.** It writes the rule only. A rule that fails is logged with the place and the type of the failure, without values.
- **A password written in `rules.catalog.url` was shown in the errors of the rule source**, which reach the process log. It is taken out of the address before anything uses it, and a warning says to use `rules.catalog.username` and `rules.catalog.password`.
- **Webhook gateway over Kafka: the `502` told the sender the name of the topic and the text of the Kafka error.** Only a sender whose signature had been accepted could see it. The detail is now in the gateway's log only.

### Added

- **Metrics `eventconductor.outbox.waiting.for.key` and `eventconductor.outbox.waiting.for.key.age`**: how many events wait for an encryption key in Kafka mode, and for how many seconds the oldest has.
- **`rules.source=rest` can sign in to the rule catalog**: `rules.catalog.username` and `rules.catalog.password`, or `rules.catalog.token`.
- **A decision table that compares with a word outside quotes is saved with a warning.** `!= GOLD` compares with a variable named `GOLD`, and with none it matches everything; the text is `!= 'GOLD'`. The same for a date outside quotes. It is shown in the rule's page and by the MCP tools, and logged. No rule changes its result.

### Changed

- **A number answered in a form reaches the process with its digits.** `12345678.90` was `1.23456789E7`, `0.0005` was `5.0E-4`, and digits beyond the seventeenth were lost over REST. A number written with a trailing zero now keeps it over REST: a guard that compares the variable as text (`price == '1234.5'`) no longer matches `1234.50`.
- **A list answered in a form reaches the process as JSON**: `["VIP","Sea view, balcony"]`, which a `forEach` reads. It was `[VIP, Sea view, balcony]`. If an expression or a worker takes that text apart, change it.
- **`null` for a form field that opened with a value empties the variable.** The process kept the old value, and only `""` emptied it.
- **Of two submissions of a task at the same time with different answers, the second is refused** (409 over REST). Both were accepted, and the task could keep one while the process had the other.
- **An `oauth2-client-credentials` credential becomes `NEEDS_REAUTH` only when its token endpoint answers 400 or 401.** Any other 4xx, or an answer that is not a token, did it too: one 429 and every step that named the credential failed until someone rotated it. Now those fail the step with a retryable `HTTP_CREDENTIAL`.
- **gRPC workers: the engine pings a connection that has been silent for 10 seconds**, and ends its stream when nothing answers within 10 more (`workflow.workers.grpc.keep-alive-time`, `0` not to, and `keep-alive-timeout`). A worker that lets a lease run out without sending anything is given no more tasks until it does, or until those 20 seconds have passed.
- **Connectors: a message, issue or comment that may have been created is not created again.** `slack/chat.postMessage`, the three posts of `microsoft-teams`, `github/issues.create`, `issues.comment` and `actions.dispatchWorkflow`, and `jira/issues.create` and `issues.comment` spent the step's `retries` after a 5xx or a lost answer, and could post twice. The step now fails and shows as an incident; a rate limit is still retried, and so is a request that was certainly not sent (connection refused, DNS, a failed TLS handshake). That is `retryOn: [connect]`, a new value for any `HTTP_CALL`. The other connector operations that were not repeated (`retryOn: []`, such as `gmail/messages.send`) have it too: they failed on a refused connection. An HTTP worker of an earlier version does not retry it. To retry as before, set `retryOn: [5xx, io]` in the step's `http`. **A definition that is already imported keeps what it had until it is imported again.**
- **`LLM_CALL`: an answer that was cut or refused fails the step.** A text answer cut at `maxTokens` completed the step as if it were whole, and one the model or a content filter refused completed it empty. They now fail with `LLM_TRUNCATED` and `LLM_FILTERED`, and are not retried: asking again is charged again, for the same end. Their tokens are still counted.
- **Kafka workers commit each task when it is done.** They committed once per poll, up to 500 tasks, so a worker that died left every one it had finished since to be run again; now it is at most the one each consumer thread had in hand. The rules worker does the same. It costs a round trip to the broker per task: nothing to notice with tasks of 50 ms, about half the rate with tasks that take no time. `eventconductor.worker.consumer.ack-mode=BATCH` goes back to one commit per poll.
- **What a failed process undoes late, it undoes under the locks it was done under.** A failed process with nothing to undo yet lets its locks go, as before, also while a worker is still doing something: the next process may go in meanwhile. When that work is reported done, or some is once the rollback has ended, the process takes the locks again before it compensates it. While another process has one of them it waits in the queue, in `ERROR`, and its log says so. It compensated while the other was at work.
- **A process that keeps its lock when it fails (`processLock.holdOnError`) leaves the queues it is in.** It was given the lock it waited for, and the next one waited for its operator.
- **Retrying a failed child process gets its parent going again**: its `PROCESS` step waits for that child again and completes with it. So do a restart, a step retried or completed by hand, and a retry from a step. The parent stayed in `ERROR`, and retrying it did the work a second time. With namespaces or flow authorization on, it takes being allowed to operate the parent too, and every process above that goes on with it; the log of each says who did it.
- **A child process its parent no longer waits for is not retried**: 409, with what to do instead. The parent was rolled back, cancelled or went on another way, it ran the child for an item of a `forEach` that failed, it has to take its lock first, or another of its steps failed too and would have the child's work undone. The table is in *Operating running processes*. The child of a parent that completed without it, or that went on with the other items (`onIterationFailure: continue`), is retried by itself, as before. The console says why too, and what was asked for and not done is in the log of the child.
- **The five commands that pick a process up say who asked for them** (`caller`, optional) on the `upstream` topic, when namespaces or flow authorization are on and the process has a parent. An application that sends them itself without `caller` can still retry any process except a child whose parent would have to go on with it. Nor can it retry such a child, with a `caller` or without, if it signs its messages and is not one the engine trusts to speak for others: it is judged as itself.
- **A child process started by a step group that fails is rolled back**, and ends `COMPENSATED`. It went on working beside the group's `onError` route, for nobody, and ended `COMPLETED`.
- **A retry from a step that goes back over several locks gives them back and takes them again in order.** So does a restart. It may have to queue for one it had.
- **A closed task is not opened again from *Form executions***: saving it as *Pending* or *Assigned* is refused, on purpose or because it was closed since the page was opened. Its step is over, so nobody would get the new answer. The answers of an open task are not changed there either.
- **An evaluation no longer waits for a rule catalog that does not answer**, once its rules are loaded: half a second at most, then the rules held. It waited up to 30 seconds, all of them at once. **A rule that is not held yet, one just created say, fails its step after that half second** if the catalog has not answered: give the step `retries`. In an embedded app and in the worker SDK that failure, and the one of a catalog that is down, can now be retried; it was final.
- **The forms engine has a migration, `V16`** (one nullable column, `form_execution_entity.submitted_at`). Forms engines of 2.60.0 go on working with it. With `forms.schema.enabled=false`, apply it before you start this version: `V16__task_submitted_at.sql`, in `db/migration/forms`, or `db/vendor/mariadb/forms` or `db/vendor/oracle/forms`, in the module's jar.
- **Kafka mode: what arrives for a process that cannot be opened, because its encryption key is missing, waits for the key** in the outbox table (`WaitingForKey`) and goes on by itself, instead of going to `dead-letter`. What comes later for that process waits behind it, in order. **An event that does not open though its process does still goes to `dead-letter`**, as do a start and a message sealed with a missing key, and nothing waits behind them. **If you watch `dead-letter` to learn of a missing key, watch `eventconductor.outbox.waiting.for.key` too**: `eventconductor.outbox.pending` does not count these. **Before going back to 2.60.0 or earlier**, which do not know them, see that none is left: `select count(*) from outbox_message_entity where status = 'WaitingForKey'`.
- **The engines warn at startup on any database whose transactions are not `READ COMMITTED`**, as they did on MariaDB.
- **The orchestrator app sets `spring.jpa.open-in-view=false`**: a request gives its database connection back after each transaction, instead of keeping it until it has answered. If you embed the engine, set it too.

### Fixed

- **Kafka mode, 2.59.0 and 2.60.0: an event being handled when the database went away could end on `dead-letter`**, and its process stopped. A read over a connection that has just been cut answers that there is nothing, and the event was taken for one that names a step or a process that does not exist. It is now handled again when the database is back. **If your database has been down with one of those versions, look at `dead-letter` for `No value present`, `No step execution with id` and `No process with id`, and send those events again** to the topic their `x-dead-letter-source` header names. In embedded mode it could stay as `Error` in the outbox.
- **A reassignment, a release or an escalation at the same time as a completion could reopen the task and lose its answers** on a SQL database, with Spring's `open-in-view` (on by default) or from the task inbox page. Each now decides on the task as it is stored.
- **A task request delivered twice opened two tasks.** The second now finds the first one's. A retry of the step still opens its own. While engines or forms engines of an earlier version are still running, a repeat that reaches one of them still opens a second.
- **Editing, disabling or rotating a stored credential while its OAuth2 token is refreshed keeps the new token.** The old one was written back, and with a provider that rotates refresh tokens a person had to authorise the credential again.
- **On MongoDB, one node at a time refreshes an OAuth2 token**, as on a SQL database. Two could use the same refresh token, and the credential was left as `NEEDS_REAUTH`. While a node of an earlier version is still running this can happen with it.
- **A token endpoint's late refusal of a secret that has been rotated meanwhile does not block the credential.** The call goes on with the new secret.
- **A remote worker that is stopping is given no more tasks over gRPC or SSE**, and what it had not started goes to another worker at once. Those tasks waited for their whole lease. It needs the new version on both sides; with an earlier one on either, it is as before. Stopping waits less than 10 seconds for an engine that does not answer, and a worker that is stopped and started again in the same application serves again.
- **A gRPC worker whose machine or network is lost stops being given tasks**, even when its connection never closes. The engine kept leasing them to it, for up to two hours.
- **A generated connector loads and sends what the document says.** A parameter or property named as a word of the expression language (`size`, `empty`, `new`, `default`…) made the connector fail to load: its input is now `sizeValue`, and it is still sent as `size`. A body declared as `application/merge-patch+json`, `application/vnd.api+json` or another JSON type went out as `application/json`: it keeps its `Content-Type`. A response that is not declared as JSON gives no outputs, and the generator now says so. Generate the connector again to get this.
- **`LLM_CALL` with a `responseSchema`: decimals keep the digits the model wrote.** They went through a double, which could change a long amount. An answer cut in the middle of its JSON now says that it was cut at `maxTokens`.
- **Webhook gateway: with Kafka down, the sender is answered within `send-timeout`.** The request waited up to 60 s for the producer, whatever `workflow.webhooks.kafka.send-timeout` said. An event larger than Kafka takes is answered `413` instead of `502`, so it is not redelivered for nothing.
- **Camel: an endpoint that hangs no longer holds up the others.** All the endpoints shared one pool of threads, so after enough hung sends the others timed out without being sent, and their messages went out later, after the step had failed. Each endpoint has its own threads; a send that did not begin in time never goes out, and its failure says so. One that began may still go out: its failure says that a retry can send it twice.
- **Camel triggers and file drops start once the definitions are imported.** They began to consume while the application was still starting: on the first start of a new definition, a message or a file that was already waiting was consumed before its trigger existed, and no process started, with no warning. They now start when the application is ready, as the Kafka consumer of inbound events does. **A Camel consumer that cannot start** (its broker is down) is then left to the context's route controller, as before: the supervising one tries it again with your back-off, and Camel's ordinary one fails the application, now when it is ready and not while it starts. The trigger routes are not in the `CamelContext` until then.
- **`PUBLISH_EVENT` over Kafka: an event larger than its topic takes fails at once, and says why.** It spent the step's `retries` on a send that could not succeed, and its failure showed only the headers of the message. It now fails with `EVENT_REFUSED` and the broker's reason.
- **A child process that undid itself, with retries left on its parent's step, failed the call that ended it** with `No enum constant … TaskStatus.AWAITING_RETRY`. On a database its lock was never let go.
- **A parent process retried while an earlier child of it was still undoing something waited for good.** It starts its next child.
- **A child process picked up while its `forEach` item waited to be retried stops when the `forEach` is run again from that step.** It went on beside the new one.
- **In embedded mode, cancelling a process that was undoing an item of a `forEach` could undo another one without its lock.**
- **A `forEach` iteration that ended after its process was cancelled started a compensation nobody finished.** A cancelled process undoes nothing; the late answer is dropped, as any other step's is.
- **Retrying a process cancelled while it was undoing a `forEach` could undo one item twice and forget another.** It undoes what is left.
- **A retry did again a compensation its fallback had already settled.**
- **After a restart, a compensation that had run before it could be taken for this run's**, and not run.
- **A retry from the first of two overlapping locks could leave two processes waiting for each other for good.**
- **A task whose node stopped between telling the engine and closing it** stayed open, and could be completed again with other answers than the process had. It keeps the answers it was sent with, marked as submitted, and completing it again closes it with those. Answers that were on an open task before, written by a task admin or by an application, do not have the mark: the person's replace them, as always.
- **A rule that was changed or deleted while a slow catalog was asked for it no longer comes back in its old form.** It could stay so until `rules.cache.ttl`, or for good with a `ttl` of 0.
- **Kafka mode: a process whose encryption key was missing for a while goes on by itself once it is back**, as in embedded mode. Its events went to `dead-letter` and it stopped until somebody sent them again. The others are not held up, and its events keep their order. **What an earlier version left on `dead-letter` still has to be sent again**, to the topic its `x-dead-letter-source` header names.
- **PostgreSQL in `REPEATABLE READ`: a process no longer stops for good at a `LOCK`** that another one took, or let go of, at the same moment. The engine still needs `READ COMMITTED`, and the documentation now says so for every database.
- **A burst of starts under a `startPolicy` no longer stops a node.** Over REST, each could hold one database connection and wait for a second: as many at once as the pool has (`DB_POOL_SIZE`) waited for each other until the timeout, with the consumers and the relay behind them. While clients kept retrying, as after some minutes without Kafka, the node did not recover.
- **Oracle: waiting for the row of a busy process no longer fails now and then with `JDBC rollback failed`.** The database's own limit and the driver's ended at the same instant, and when they crossed, a wait that should have been tried again was taken for a defect of the event. The driver's is now 5 seconds longer than `workflow.process-lock-timeout-seconds`.

## [2.60.0] - 2026-12-27

### Security

- **Kafka mode: sensitive variables travelled unencrypted on the `outbox` topic**, the engine's own (and on `messages`, with sharding), in every version since 2.32. **Upgrading does not close it by itself: once every engine runs 2.60.0, set `workflow.encryption.seal-outbox-topic=true` on all of them and restart them, one at a time if you like.** Until then the engine warns at each start. It is off by default because earlier engines cannot read the sealed events: before going back to one, turn it off and let the topic drain. What is already on the topic stays there until its retention ends; restrict who can read it.
- **Declaring `sensitiveVariables` in the file of a definition that was already stored now takes effect** (classpath definitions on a SQL database). The stored definition keeps everything else and gets the protection it lacked, as a new version. **If you added them in an earlier version, check which version runs: new processes kept those values in clear.** Running processes stay on theirs.
- **The label of a `forEach` iteration that reads a sensitive variable is masked** in the views, the log and the database. It was shown in clear.
- **The process log masks the texts and numbers inside a sensitive JSON value too** (4 characters or more), when an error quotes one of them. It looked for the whole value only. Lines already written keep them.
- **While the definition of a process cannot be read, its variables are treated as sensitive**, not as if none were.
- **`HTTP_CALL` and polls refuse a value that climbs out of its path segment**, `..` between encoded separators included: the step fails with `HTTP_REQUEST` and nothing is sent. A server or proxy that decodes the path could take the request, with the connection's credential, out of its base URL.
- **File jobs and mail attachments do not follow a symbolic link out of their location**: `BAD_FILE_NAME`. Whoever could leave links in the directory could have another file read. If you use such a link on purpose, declare its directory as a location.
- **A start waiting for its `startPolicy` that cannot be read back no longer counts for the others of its key.** Synchronous starts of that key were answered 429 meanwhile. It is set aside, with an error in the engine's log and `outcome="unreadable"` in `eventconductor.flow.starts`, and goes when it can be read. One the engine refuses every time, because its workflow is gone, say, is set aside too (`outcome="refused"`). Both are tried again every five minutes. **Before going back to 2.59.0**, which does not know them, see that none is left: `select count(*) from flow_control_pending where kind like '%ASIDE'` (on MongoDB, `ec_flow_pending`). Give the engine the missing key and wait five minutes for them to go; note down and delete the ones that cannot.
- **A variable that looks encrypted and cannot be opened is refused when it comes in**, with a 400, synchronous invocation included. It left a process nobody could read.

### Added

- **SQL and extract job parameters: `name:binary`** binds base64, and `name:timestamp` also takes a time without an offset, for a column that has none. `name:time` binds a time of day.

### Changed

What a SQL job hands to the process, and an extract writes, for some columns. The table is in *Batch Data Automation*:
- **A time with its zone keeps it**: `2026-07-01T10:00Z`. It came as the worker's local time with no offset. On H2 it already came like this.
- **Binary is base64.** It came as null, and an extract wrote an empty field. **A `select *` over a table of large documents now fails its step** with `RESULT_TOO_LARGE`, before it commits, where they used to be null: leave the column out. The limit is 768 KB for a binary value and 8,388,608 characters for the whole result.
- **PostgreSQL `json`, `jsonb` and its other own types are their text**, in a SQL job. They came as `{"type":"jsonb","value":"…"}`: read `booking` where you read `booking.value`. Extracts already wrote the text.
- **An extract fails on a character its `charset` does not have**, with the row and the column. It wrote a question mark.
- **An import fails on a file that is not in its `charset`**, with the line. It stored `�` in place of those characters.
- **An extract's query runs in a transaction**, committed once its file is in place. One that also changes data (`delete … returning`) is now undone when the file is not written.
- **`worker-mail` sets SMTP timeouts when `spring.mail.properties` has none**: 10 seconds to connect, 60 to wait for a reply or a write. They apply to everything that sends with the application's mail sender. A server that takes longer to accept a message needs a longer `mail.smtp.timeout`.
- **An event that would start a process over the engine's input limits is an `ERROR` receipt**, as one whose template fails already was. In embedded mode `POST /workflow/api/events/{destination}` answered 400, and the triggers after that one did not act.
- The polling module has a migration, `V2` (three columns in `poll_trigger_state`). With `workflow.schema.enabled=false`, apply it before you start this version: `V2__poll_refused_items.sql`, in `db/migration/polling`, or `db/vendor/mariadb/polling` or `db/vendor/oracle/polling`, in the module's jar.
- **Keep `workflow.consumer.process-parallelism` below the connection pool (`DB_POOL_SIZE`), not at it.** Some of the engine's transactions take a second connection for a moment. The documentation said "at or below".
- **File drops, `claim: move`: `data.name` is the file's name in `claimed/`.** It is another than the one it arrived with only when a file of that name was still there: `orders-20261201095900000.csv`. A job that reads `claimed/` by `data.name` needs no change. **If a trigger's `filter` compares `data.name` with one exact name, compare `data.originalName`**, which is new, and a `businessKey` made of `data.name` alone is now a different one for that second file.
- `GET /workflow/api/processes/{id}`, for a process whose encryption key is missing, answers 503 naming the key. It was a 500.

### Fixed

- **MariaDB: a result larger than `max_allowed_packet` always fails its step at once.** The server closes the connection over it, sometimes before saying why, and the engine took that for an outage: an embedded worker was run again every half second, hundreds of times. The engine now measures the variables before it sends them. It is the same when the engine itself makes them too large: a `forEach` whose collected results do not fit, or a `TRANSFORM`, fails with `VARIABLES_TOO_LARGE`, where its process stayed `RUNNING` with no reason in its log. A `forEach` on MongoDB too.
- **A `forEach` that collects more than 20 million characters fails with `VARIABLES_TOO_LARGE`**, on every SQL database. The result was stored, and then its process could not be read any more.
- **Embedded mode with a SQL database: a worker is not run again because its answer could not be stored.** When the connection was lost at that moment, the task was delivered again and the worker repeated its work. Its answer is now kept and stored when the database is back. If the node stops meanwhile, the task does run again.
- **Two `overwrite` jobs for the same table at once leave one copy.** Both copies stayed, also when a task was delivered again with its first run still at work. The second now waits for the first, on PostgreSQL, MariaDB, MySQL, Oracle and SQL Server. On Oracle other writers to the table wait too. The wait ends with the task's cancellation, and fails the step with `OVERWRITE_TIMEOUT` after the job's `queryTimeout`, or 30 minutes for an import. On another database it only covers one worker process.
- **A SQL job that returns an array, or a type that cannot be read, no longer fails after it has committed.** Each retry did its work again. An array arrives as a list; what cannot be read fails with `UNSUPPORTED_TYPE` and nothing is committed.
- **A large extract does not fill the memory on PostgreSQL**, and neither does a `result: rows` over `maxRows` or a `result: first` on any database. The rows were all read first.
- **A file with a byte order mark is imported**, as Excel's "CSV UTF-8" has. Its header was refused, or the mark was stored in the first value.
- **A `CLOB` is extracted as its text**, and so are XML and Oracle's times with a zone. The file had the driver's name for them.
- **A time with its offset is imported into a column with a zone** on PostgreSQL and Oracle.
- **A time without a zone keeps its hour when the worker's own zone skips it**, on the night the clocks go forward. `02:30` came as `03:30`.
- **A `TIME` keeps its fractions**, and a MariaDB one past 24 hours its value: `30:15:00` came as `06:15`. On PostgreSQL it can be imported too.
- **A `move` between file systems that stopped between its copy and its delete is finished by the next delivery.** It failed with `FILE_EXISTS`.
- **File drops, `claim: move`: a file is not replaced by the next one of the same name.** If the first had not been read yet, its content was lost and both processes read the second.
- **File drops, `claim: move`: a node that dies between moving a file and starting its process does not lose it.** Another node, or the same one when it is back, hands it over. A file whose trigger is paused goes back to the drop instead of staying in `claimed/` without a process.
- **File drops: new files start however many stay in the drop.** With `maxPerPoll` (100) files already handled in it, no new one started.
- **File drops and polling triggers: one file or item the engine refuses does not hold back the ones behind it.**
- **Polling triggers: an item is only remembered once its trigger has taken it.** One read while the trigger was being paused, or whose template failed, never started, not even after resuming or correcting the trigger. See *Items the trigger does not take*, in *Polling triggers*.
- **`HTTP_CALL` and polls read the answer in the `charset` it declares**, and parse JSON that begins with a byte order mark.
- **Remote workers over HTTP: an answer that stops halfway is given up after `request-timeout`.** The worker stopped asking for tasks, or stopped renewing the leases of the ones it was running. The same goes for a refused SSE stream, and for the standalone HTTP worker when it asks the engine for a credential.
- **Every other HTTP request of the engine and its workers is given up when the answer stops halfway**, within the timeout it already had: tokens and keys of an identity provider, OAuth2 credentials, the rule catalog, the webhook gateway, the connector generator and the generated Java HTTP worker (regenerate yours).
- **An email whose sender or recipient the server refuses for good (5xx) fails at once with `MAIL_REJECTED`**, as documented; it used its retries.
- **A process brought back inside a `LOCK` … `UNLOCK` section takes its lock again before it goes on.** It had let the lock go when it failed or was cancelled, and a retry (of the process, of a step, or in a batch), or completing its failed step by hand, put it back inside without it, beside whoever had the lock by then. Its `LOCK` step now waits its turn in the queue, and the process graph says why. Retry from step already did this; it now also holds back a parallel branch inside the section, and takes the `processLock` before the locks of the steps.
- **A process picked up after one branch failed does the `forEach` of the other branch too.** The failure stopped it, and nothing brought it back: after a retry, or completing the failed step by hand, the process ended `COMPLETED` with those iterations not done and the steps after them `CANCELLED`. It now goes on with the iterations it had left. A process that had already failed when you upgrade still leaves them out: run it again from a step before both branches.
- **Retry from step is no longer refused because of a failure the flow had handled** by a group's `onError` route.
- **A process rolled back while one of its steps queues for a lock shows that step `CANCELLED`.** It stayed `WAITING_ON_LOCK` for good, though the process had left the queue.
- **MariaDB in `REPEATABLE READ`: a process no longer stops for good when it queues for a lock as it is let go, or starts waiting for a message as it is being kept.** `READ COMMITTED` is still the isolation the engine needs; the warning at startup now says what can happen without it.
- **MariaDB 11.6.2 and later in `REPEATABLE READ`: "Record has changed since last read" (error 1020) is tried again**, like a deadlock. The event was parked as defective and its process stopped. An operator's command in embedded mode is tried again too, for this and for a deadlock.
- **MongoDB: a lock taken by another step of the same process, because the one that queued first was cancelled, is not taken away a minute later.**
- **MongoDB and memory: a worker's answer kept through an outage does not wait for the workers of other processes.** One thread told them all, and it also ran the workers of the next steps. There are four now; the answers of one process are still told in order.
- **A missing encryption key stops only the processes sealed with it.** One of them with a timer or a timeout due stopped the timers, timeouts and retries of every process, and on MongoDB the lists of processes and incidents answered 500. Now the others go on, the lists show it with its values masked, and it goes on by itself when the key is back. On a SQL database, one that was given a lock meanwhile goes on when the lock's lease ends, 15 minutes at most by default.
- **An event whose encryption key is missing waits for it.** It was set aside as `Error`, so its process never went on, even with the key back. It now stays `Pending` and is tried again, without holding up other processes. If this happened to you, put the key back and run `update outbox_message_entity set status = 'Pending' where status = 'Error'`, after looking at what else is there.
- **A worker's answer with an encrypted value that can never be opened, altered or badly formed, fails its step** with `WORKER_REPLY_REJECTED`. The step waited for good, and over HTTP the worker was told to try again.
- **File drops, `claim: move`: a file its trigger had already used is put away although the trigger is paused.** It went back to the drop at every look until the trigger was resumed.
- **An engine that refuses to start for lack of encryption keys no longer touches stored work first.**
- **A stopping engine waits for the embedded task in progress** also with `workflow.embedded.worker-threads=0`, the default. It abandoned the task at once and the next node ran it again. The wait is `workflow.embedded.worker-shutdown-grace-ms` (10 s) at most, and there is none when nothing is running.
- **MongoDB: a node that stops while it looks at the locks no longer leaves them unattended for up to a minute.**

## [2.59.0] - 2026-12-26

### Security

- **A start that waits for a `startPolicy` (debounce, or a throttle's queue) keeps its sensitive variables encrypted.** They were stored in clear, in `flow_control_pending` or `ec_flow_pending`, until the start was released, although the definition declares them in `sensitiveVariables` and encryption is on. Every database is affected. Starts stored before the upgrade are still read and leave the table as they are released. Backups made before may hold values in clear.
- **A start waiting for its `startPolicy` that cannot be read back does not hold up the ones behind it.** Whoever could start a workflow could stop the later starts of the same key.

### Added

- **`eventconductor.database.writes.refused{reason}`** counts the writes the database refuses because it is read-only or out of space, and the engine logs it once a minute with what to do. Alert on it: processes do not advance meanwhile.

### Changed

- `BufferedMessageRepository.take` is now `find`, which leaves the message where it is, and `claim`, called as the step is completed. It only matters if you have your own implementation.
- **Kafka mode, `auto-create-topics=false` or ACLs: a task for a topic that does not exist, or that the engine may not write to, fails its step** with `TASK_NOT_DELIVERABLE` after `workflow.kafka.unreachable-topic-grace` (`5s`). It used to wait until somebody created the topic or corrected the ACL, and everything else waited with it. Retry the step once it is corrected.
- **A `LOCK` or a `processLock` is no longer lost after `workflow.lock.lease-ms` while its process is alive.** A process that is stuck keeps it: cancel it to let the next one in.

### Fixed

- **A message kept for a step (`buffer`) is not lost when the step cannot be completed with it.** It was removed first, on every database, so a failure right then left the step waiting for good.
- **MongoDB: an embedded worker that takes over a minute runs its task once.** Another node took the node at work for dead and ran it too. The same went for a task a rate limit had held back.
- **MongoDB: a node that dies no longer takes with it the task of a step reached from an embedded worker's answer.** Only the first step's task was delivered again; the process stayed `RUNNING`.
- **MongoDB: a start that fails in the first steps of its process keeps its `Idempotency-Key` and its place in the `startPolicy`.** The caller's retry started a second process, and a `singleton` ran twice.
- **MongoDB and memory: a start does not wait for the embedded worker of another start with the same `startPolicy` key.**
- **MongoDB: a step whose variables do not fit in a document fails with `VARIABLES_TOO_LARGE`.** The process stayed `RUNNING` with no word of why. The limit is in *MongoDB*, in *Configuration*.
- **MongoDB: a node that loses its connection as it lets go of a process or of the cron goes on with it when the database is back**, not minutes later.
- **MongoDB: a node does not write over what another one saved since it read it.** A task held back by a rate limit went out after its process had been cancelled.
- **MongoDB: the purge does not remove a process that is being retried.** The retry's task went out for a process that was no longer there.
- **MongoDB: the nights the clocks change do not deliver an event twice, nor hold one back for an hour.**
- **MongoDB: starts that lose the race for a business key leave no steps behind.**
- **MongoDB: a worker's answer that cannot be stored during an outage is not lost if its node stops.** Its task is delivered again by another node. While the node runs, the worker is not run again by it, however long the outage lasts.
- **A child process that fails on its `processLock` key tells its parent.** The parent stayed `RUNNING`.
- **A process keeps its lock for as long as it works.** A `LOCK` or a `processLock` was lost after `workflow.lock.lease-ms` (15 minutes) with its process still inside, on a person's task or a long timer for example, and the next process went in with it. The lease is now renewed while the process runs, is paused or is being rolled back, and only frees the lock of a process that is over. **If you relied on the lease to get past a stuck process, cancel that process instead.** While nodes of an earlier version run, they still take the lock away.
- **The log line of a parked event is cut to 4,000 characters.** It carried the whole event, up to megabytes. It now starts with the event's type and process; the event is whole on the `dead-letter` topic.
- **The process index no longer keeps a finished process as running when the clocks of two pods differ.** The index keeps the latest state by its time, and the end written by a pod whose clock was behind looked older than the start. The process now remembers when it was last announced and the next time is always later (migration `V73`, column `process_entity.announced_at`). A row that is already wrong stays so until its process changes state again.
- **Kafka mode: a definition that names a missing or forbidden topic no longer stops the other processes.** Each send to a missing topic held every other send of the engine for a minute, and the refused task was sent again without end in front of the rest of its partition. The same goes for the destination of a `PUBLISH_EVENT` and of a lifecycle event. A broker that is down is still waited for.
- **Kafka mode: a message delivered again no longer completes a second wait.** When a pod died, or lost its partitions, between saving a message's effect and committing its offset, Kafka delivered the message again. If the process had reached another `WAIT_FOR_MESSAGE` for the same message and key (the next step, the next pass of a loop), that one took it too. The engine now records each delivery with the step it completes (migration `V73`, table `message_delivery`, kept for `workflow.messages.delivery-retention`, `P1D`). Two equal messages sent on purpose are still two. A producer that sends the same message twice can give both the same `deliveryId`.
- **A database that is read-only or out of space for a while no longer loses work.** What arrived meanwhile was parked as defective: Kafka events went to `dead-letter`, and embedded processes stayed `RUNNING` or ended in `ERROR` with their work done. It is now tried again until the database takes it, on PostgreSQL, MariaDB and Oracle. In embedded mode, a worker whose answer could not be stored no longer fails its step: with threads of its own (`workflow.embedded.worker-threads`) the answer is kept and told again, and without them the worker runs again, so it must be idempotent.
- **Oracle: an empty lock or correlation key works, as on the other databases.** Oracle stores it as NULL, and the process stayed `RUNNING` for ever. A wait that is stuck this way is repaired when the engine starts.
- **A computed key of more than 255 characters fails its step**, with the reason in the log, for `LOCK`, `WAIT_FOR_MESSAGE` and `awaitReply`; for a `processLock` it fails the process. The process stayed `RUNNING` for ever.
- **MariaDB and Oracle: two installations on one server no longer hold up each other's jobs.** Their locks had the same name. Upgrading node by node is safe, with one exception on MariaDB when several installations share the server: read *Distributed locking* in *Configuration* first.
- **MariaDB: a result that makes the process larger than `max_allowed_packet` fails its step** with `WORKER_REPLY_REJECTED`. The task was sent to its worker again without end.
- **Oracle: waiting for a process's row ends at `workflow.process-lock-timeout-seconds`** also behind a proxy or a port forward that loses the driver's cancellation.
- **The listings of processes and step executions show every row once.** Rows with the same time, such as steps not started yet, could be repeated on one page and missing from another.

## [2.58.5] - 2026-12-26

### Fixed

- **A compensation gets what its own step reported even when a later step wrote the same variable.** With two steps that report a `bookingId`, both compensations got the second one, and the first booking was left standing. The same goes for a compensation's fallback, and for a compensation that is a `TRANSFORM`, `PUBLISH_EVENT`, `REPLY`, `LOCK` or `UNLOCK` step. It does not reach what a step reported while the engine was 2.52 or earlier: those versions did not keep each run's result, so a process started with them still compensates that work with the last value.
- **A loop over several steps is undone in the reverse of the order it ran.** Two passes over a room and a car were undone car, car, room, room; now car, room, car, room. A step group that recovers and an abandoned branch are undone in that order too.
- **A wait keeps its date when the process is paused and resumed after the date was changed.** It went back to the date it started with.
- **A wait with a `timeout` and a `deadline` keeps the deadline when the variable it reads is removed.**
- **Changing the date of a wait no longer takes it past its group's timeout.**
- **On MongoDB, an engine that stops while it starts the next pass of a loop goes on with that pass when it comes back.** The process could skip steps, or end `COMPLETED` without having done them.
- **On MongoDB, an engine that stops while it starts a compensation again undoes what was left.** The process could end `COMPENSATED` with work still done.
- **On MongoDB, a `TRANSFORM`, `PUBLISH_EVENT`, `REPLY`, `LOCK` or `UNLOCK` that undoes several runs, and was interrupted while it started, no longer runs on its own account with the process's variables.**

## [2.58.4] - 2026-12-26

### Security

- **The admin console asks the same authorization as REST and MCP for every action on a process.** Namespace isolation and `requiredRoles`/`requiredScopes` apply to the list's Retry, Restart and Cancel, to the Steps page's Retry, and to the process page's actions, Copy state and dialogs. In a bulk action on processes, the rows you may not operate on are reported and the others are carried out.
- **Buffered messages respect namespace isolation on both sides.** A wait takes the newest kept message it may receive, and a message is kept for its sender's own wait even when another namespace waits for the same name and key.
- **The event signature (`ecauth`) covers all of the data.** The signature changes only for data that is not one single JSON value: if you send such data, upgrade producers and consumers together.

### Changed

- **`jsonParse` and `json:parse` fail on text with anything after the first JSON value**, instead of returning that first value.
- **A webhook endpoint with `subject-pointer` refuses with 400 a body that is not one single JSON value.**
- **The engine warns at startup when the JVM's zone changes its clocks**, and recommends `-Duser.timezone=UTC`. Read *The server's time zone* in *Scheduling & Deadlines* before changing it with processes waiting.
- `BufferedMessageRepository.take` takes a predicate. It only matters if you have your own implementation.

### Fixed

- **A compensation, or a compensation's fallback, can be a `PUBLISH_EVENT`, `TRANSFORM`, `REPLY`, `LOCK` or `UNLOCK` step.** The engine started it and never did its work, so the process stayed in its rollback for good. The same happened to the retry of a `PUBLISH_EVENT` that had timed out.
- **A compensation shared by several steps undoes all of them when its fallback runs.** The fallback of one failed compensation was taken as having undone every step that names it, and the process ended `COMPENSATED` with work still done. The compensation now runs again for what is left.
- **The fallback of a compensation runs in a compensating `END` and in an operator's rollback too.** It was cancelled with the rest of the flow.
- **The branches of a process that wait for the same lock all go on when the process gets it.** Only one of them did.
- **A step cancelled while it waited for a lock no longer takes it later.** The lock stayed with a process that did not use it. It now goes to the next one waiting.
- **An operator's retry of a step whose group timed out gives the group its time again.** The step timed out as soon as it started, on every retry.
- ***Retry from step* is refused when a group in its path failed and the flow went on by the group's route**, as retrying or completing the step already were. It ran again on top of work that had been undone.
- **A loop repeats the steps of an `onTimeoutStepId` route.** From the second pass on, the reminder sent when nobody answers was not sent.
- **A step that completes after its timeout failed the process is compensated**, as one that completes after a cancellation was. Its work was left done in a process that said `COMPENSATED`.
- **Kafka mode: a record too large for the broker no longer stops anything else.** The engine and the workers sent it again without end, as if the broker were down. A task that does not fit, or whose `topic` is not a valid name, fails its step with `TASK_NOT_DELIVERABLE`; a worker's result that does not fit fails it with `WORKER_REPLY_REJECTED`, and the work is done once; an inbound event that does not fit is parked; a dead letter that does not fit is replaced by an outline. A `PROCESS` step whose child cannot be asked for fails like a task. Any other outbox row the broker refuses for its size is kept with status `Error` and is not sent again.
- **Kafka mode: only the defective event is parked.** The other events of its process that arrived in the same poll were parked with it, a worker's good reply for example.
- **Kafka mode: a topic with the name of a bean keeps its own Kafka settings** (`spring.cloud.stream.kafka.bindings.<topic>.*`: its retention, its compression).
- **MariaDB: the tables of buffered messages and cron state compare text exactly and take any character**, like the others, whatever the database's default is (migration `V71`).
- **A webhook delivered over REST arrives whole.** JSON Lines, and text that starts like JSON, were cut after the first value.
- **`HTTP_CALL` and Camel keep a body that is not one single JSON value as text**, instead of its first value.
- **An embedded `RULE` step writes maps and lists as JSON and numbers in plain notation**, as the Kafka rules worker does.
- **A `copy` transfer delivered again succeeds** when the destination already has the same content. With other content it still fails with `FILE_EXISTS`.
- **A guard compares an amount with cents.** A process variable is text, and `amount > 1000` failed for `1200.50`; a guard that fails counts as false, so the step was skipped or the process waited for ever. A text in decimal notation is now compared with a number as an exact decimal, for `<`, `<=`, `>`, `>=`, `==` and `!=`, on either side. An identifier of more than 2^53 no longer equals its neighbour. **A process that such a guard was holding may go on after the upgrade.**
- **The process log says that a guard could not be evaluated.** It still counts as false; the error, with the guard and the reason, is written once per step.
- **`overlap: skip` starts one process at a time with Kafka too.** A scheduled process is created asynchronously, and one not created yet counted as finished: after an outage, `misfire: fireAll` started several at once. It now counts as running for `workflow.flow-control.creation-grace` (`PT5M`), and a scan starts one occurrence at most.
- **An hour is an hour the night the clocks change.** With the JVM in a zone with daylight saving, a `PT1H` timer, timeout, retry backoff, throttle or rate-limit window was an hour short in spring and an hour long in autumn, and a date with an offset could fire early. Durations are now elapsed time. What is stored does not change. Within the hour repeated in autumn a local time is ambiguous: nothing is early, but a wait that touches it may end up to an hour late.
- **A date that cannot be stored fails its timer.** With a date at the far end of the calendar (`LocalDate.MAX`, "no end date") the process stayed `RUNNING` for ever. A moment outside the years 1 to 9999 now ends the step in `ERROR`, with the reason.
- **A decimal keeps the digits it was sent with.** `1234567890123456.78` sent over REST was stored as `1.2345678901234568E15`, and `12500000.50` inside a JSON variable reached a worker as `1.25000005E7`. Decimals are now exact and written without an exponent. **Trailing zeros are kept:** `1.10` is stored as `1.10`, no longer as `1.1`; an expression that compares it as text sees the difference, and a request repeated with the same idempotency key across the upgrade is refused if it has such a decimal.
- **`jsonParse` and `json:parse` accept a variable that holds JSON.** It reaches the expression as structure already, and they took only text. The date functions also read epoch milliseconds (thirteen digits) from a variable, which is text.
- **A search attribute reads inside a JSON variable.** `${address.region}` indexed nothing. An attribute that cannot be evaluated is now a warning in the engine's log, once per definition version.
- **Documentation:** `workflow.lock.lease-ms` is not renewed, so it must be longer than your longest critical section; and MariaDB ignores spaces at the end of a key.

## [2.58.3] - 2026-12-26

### Changed

- **Spring Cloud 2026.0.1.** Its `StreamOperations` has two new methods, `sendToBinding(…)`; the engine's implementations have them too. An implementation of your own (a test double, for example) needs them to compile with this version.

### Fixed

- **An application starts when the Kafka broker is down, without waiting for it ([#992](https://github.com/miguelperezcolom/eventconductor/issues/992)).** Each consumer waited for the broker in turn before the web server started, so the orchestrator answered nothing, health included, for more than a minute. The start now waits 10 s at most (`workflow.kafka.startup-wait`); the consumers are bound in the background when the broker is back. Meanwhile liveness and readiness are up and `/actuator/health` says `DOWN`, in 5 s instead of a minute.
- **A broker that is down no longer floods the log.** The Kafka admin client repeated one INFO line about a thousand times a second; its logger is now at `WARN` unless you set it.

## [2.58.2] - 2026-12-25

### Fixed

- **MongoDB without a replica set: a write the engine has confirmed is no longer lost when the database is killed.** The engine asked for `w: majority, j: true`, and a standalone MongoDB confirms that before its journal is written. Killed in that moment, it could lose, for example, one step of a process that was being created; the process then ended `COMPLETED` without running it. On a standalone server the engine now writes with `w: 1, j: true`, which does wait for the journal. Replica sets and sharded clusters keep `w: majority, j: true`. If your connection string sets `w=majority` for a standalone server, remove it.

## [2.58.1] - 2026-12-25

### Fixed

- **Kafka mode: a topic can have the name of a bean of the application.** Spring's `StreamBridge` looks the name up among the beans before it opens a channel, so nothing could be sent to a topic called like a console page (`messages`, `processes`, `schedules`, `incidents`…) or like a bean of your own application. It hit the topic of a `PUBLISH_EVENT` destination (the process ended in `ERROR`), the `topic` of an `ACTION` step (the worker never got the task) and, with sharding, the engine's own `messages` topic, so `SEND_MESSAGE` did not reach any shard from the orchestrator image.
- **The test worker no longer stops consuming after one failed task.** An error while handling a task (its database away, or the same task delivered twice at once) ended its Kafka subscription: it kept running and holding its partitions, and did no more tasks until it was restarted. It now tries the task again and goes on with the rest. Only the test worker did this; the workers you build with `worker-kafka` were not affected.

## [2.58.0] - 2026-12-25

### Added

- **A model can write a workflow definition over MCP and have it checked.** `listStepTypes` gives the step types and an example, `describeStepType` the fields of one (and, once, those any step can have), and `validateWorkflow` runs the checks of an import and returns every problem, without storing or starting anything. A person still publishes the definition. Guide: *AI Integration Overview*.

### Fixed

- **Kafka mode: saving, publishing or deleting a rule tells the remote runtimes again.** The rules page and the binding that carries the catalog's events had the same Spring bean name, so sending the event failed. The change was stored, but the rules screens said "Something went wrong", and a remote runtime kept the rule it had cached until `rules.cache.ttl` ran out. The same happened through MCP and with an import.
- **The rules screens say what is wrong with a definition** (its syntax, or what the schema refuses) instead of "Something went wrong".

## [2.57.0] - 2026-12-25

A security release for applications that embed the engine and whose Spring Security covers only some paths. Security
advisory: [GHSA-3vph-rx26-2w6f](https://github.com/miguelperezcolom/eventconductor/security/advisories/GHSA-3vph-rx26-2w6f).

### Security

- **A Spring Security filter chain protects the engine only where it matches.** In an application that embeds the engine with no `workflow.message-api.api-key`, any `SecurityFilterChain` bean counted as protection for the REST API, the consoles, MCP, `GET /rules`, the connector catalogue and unsigned git-import webhooks. A chain limited to other paths (`securityMatcher("/private/**")`) never sees those requests, so they were answered to anybody who could reach the port. Now a request comes in through this rule only when one of the application's chains matches it; otherwise the API and unsigned webhooks answer `401` and the consoles `403`, as without Spring Security. **Who has to act:** an embedded application whose chains all have a `securityMatcher` that leaves the engine's paths out: add a chain that covers them, or an API key. A chain without a matcher, and the standalone apps, are unaffected. See *Secure by default*.

### Added

- **Generate a worker from a task contract or from a step.** `worker-codegen` turns one `.task.yaml` into a whole worker project — typed input and output, a handler interface with the contract's business errors, the wiring, a starter handler, a test and a README on running it against the local engine — in nine targets: Spring Boot task module and task service, plain Java over the HTTP worker API, Quarkus and Micronaut (HTTP worker API, no extension), a plain handler for an embedded engine (found by `ServiceLoader` through worker-api's new `TaskRegistrationProvider`), plain Java on kafka-clients (manual commits, refused replies redelivered, redeliveries answered without running the handler twice), Python and TypeScript. Generated files are rewritten on each run; starter files (the handler, its test, the build file) are kept. From an `ACTION` step that has no contract, the contract is drafted from its `input`/`output` mappings and `task:` is inserted on the step, nothing else touched. In IntelliJ (*Generate Worker…* and an Alt+Enter intention on the step; for an HTTP target it offers to serve the topic on the local engine and start it), VS Code (a CodeLens on every `ACTION` step, running the goal) and the Maven goal `eventconductor:generate-worker`. Python workers use the existing `sdks/python` client; TypeScript workers a new dependency-free client, `sdks/typescript/eventconductor-worker` (not yet on npm). `examples/workers` has one project per target from one contract, with business logic and tests, built in CI with a regeneration drift check. Guide: *Generating Workers*.
- **Kind suffixes for the other definition files:** task contracts `*.task.yaml`, forms `*.form.yaml`, connectors `*.connector.yaml` (and `.yml`), so every editor reads them as YAML. The bare `.ectask`, `.ecform` and `.ecconnector` keep working everywhere. A file that declares a kind is never read as another one — a contract is never imported as a workflow — in the engine's directory and classpath imports, the Maven plugin, and both IDE plugins (`EcFileKinds`). Generators, the bundled connector pack and the examples now use the new names.
- **arm64 images.** Every standalone image (`orchestrator`, `forms`, `rule`, `projector`, `worker`, `http-worker`, `llm-worker`, `webhook-gateway`) is published for `linux/amd64` and `linux/arm64`: `<version>` and `latest` are a multi-platform index, so Apple-silicon Macs and arm64 nodes pull a native image instead of running the amd64 one under emulation. Each platform is scanned by Trivy before anything is pushed, has its own CycloneDX SBOM on the release, and is signed (cosign, `--recursive`) and covered by the build provenance, as is the index. The per-platform images are also tagged `<version>-amd64` and `<version>-arm64`.
- **`SHA256SUMS` on every release**: the SHA-256 of each attached file (jars, their `.sha256`, SBOMs), written by a job of its own once every other file is on the release; it fails, rather than publishing a partial list, when a file the workflow attaches is missing. `.github/scripts/test_release_workflow.py` (run by Workflow lint) keeps it waiting for every job that attaches a file and listing each by name. *Verifying a release* shows how to check it.

### Changed

- **Image SBOMs are per platform**: `<app>-standalone-app-<version>-linux-amd64.cdx.json` and `…-linux-arm64.cdx.json` replace `<app>-standalone-app-<version>.cdx.json`.
- **The git-import webhook on the standalone apps no longer needs HTTP Basic once it has a secret.** With `workflow.git-import.webhook-secret` (or `tasks.`, `forms.`, `rules.git-import.webhook-secret`) set, `POST /workflow/webhooks/{provider}` (and `/forms/webhooks/…`, `/rules/webhooks/…`) passes the chain without credentials and the endpoint's signature or token check decides (`401` otherwise). A git provider no longer has to carry a console password in its payload URL. Without a secret, nothing changes: the webhook stays behind Basic.

### Fixed

- **MongoDB: an operation cut short by the database going away is finished instead of left half done.** MongoDB has no transaction around an operation, so what was stored before the cut stayed as it was and, in the cases below, nothing finished it, not even repeating the request. The process now carries, in the same write as its new status, that an operation is unfinished, and the outbox relay finishes it after `workflow.mongo.outbox.inline-grace-ms`; repeating the request finishes it at once wherever the request is still accepted. Found by a review of the engine and by a new test that takes the database away at every write of 25 scenarios:
  - **cancel** (also of a process whose saga is rolling back): the process was `CANCELLED` or `COMPENSATION_FAILED` with steps still at a worker or waiting their turn;
  - **retry** of a cancelled process, **retry from a step**, **restart** and **resume**: the process stayed `CANCELLED`, `ERROR` or `RUNNING` with nothing running. A restart asked for again kept the variables the failed run had written, and a resume asked for again moved timers and retry waits twice;
  - **`CONTINUE_AS_NEW`**: the run ended and the next one was never created;
  - **`PROCESS`**: a child that had ended was run a second time;
  - **`TRANSFORM`**: its variables were computed twice, the second time from their own result.
- **MongoDB (and the memory store): a compensation no longer runs twice, and an `END` with `compensate: true` no longer ends `COMPLETED` without compensating, when two events of the same process are handled at once.** Both threads work on the same copy of the steps: each took the compensation for not started, and one could recompute the process's status from steps the other was still moving. With a compensation over several runs (a forEach, a loop) the rollback could then end with some of them not undone. Seen only after an interruption, when the outbox relay delivered an event again beside the thread already working on that process.
- **Embedded mode: a worker's failure is recorded even if the database was away when it happened.** The engine gave up after one attempt, and the step stayed in flight until its timeout, or for good without one. It now tries again until the database takes it, for as long as the application runs.
- **A parent process no longer waits for good for a child that has ended.** A child process is stored as ended and its parent's `PROCESS` step is told next. When the database went away between the two, the event was delivered again, but the child's status did not change that time, so nobody told the parent and it stayed `RUNNING`. In embedded mode: on any database when the child failed, on MongoDB also when it completed. The parent is told now whenever an event of an ended child is handled and its step is still waiting on that child. Found by the chaos nightly (#983).
- **MongoDB: a task's dispatch is no longer lost when the database is unreachable for a moment.** The HTTP worker queue talks to the MongoDB driver directly, and the driver's own failures for a database it cannot reach (a broken or refused socket, no server within the selection timeout) were taken as defects: the event that dispatched the task was parked, the task never queued, and the process stayed `RUNNING` for good. They are retried now, as their Spring-translated forms always were. Found by the chaos nightly (#983).
- **A compensation or a forEach whose runs were only partly stored no longer leaves the process `RUNNING` for good.** When the database went away between storing a container (a step group's compensation, a saga rollback over a forEach or a loop, the cleanup of a branch an XOR join abandoned, a forEach) and storing its runs, nothing added the missing runs: the process waited for them forever. The next delivery of any event of the process now adds them, rebuilt as they were first written, and never one that is there. A compensation's container and its runs are written under the process lock, so with JPA they land together or not at all, and a step-over never sees a container half-written by a live writer; a saga rollback over several runs no longer stores a stray extra run when its first write is retried. Found by the chaos nightly (#983).
- **The outbox relay takes tied messages in the order it sends them.** Messages of one process with the same timestamp were claimed in whatever order the database chose, but sent by timestamp and id. A batch filled entirely with messages waiting for a tied one it had left out sent nothing, and the next pass could pick the same batch again. With the default batch of 100 that takes a hundred tied messages; with a small `workflow.outbox.batch-size`, few. The claim now orders by timestamp and id on every database.
- **File jobs write to a temporary file of their own.** An `EXTRACT`, and a copy (or a move between file systems), wrote to `.<name>.part` before moving it into place. Two runs for the same file shared it, so each could truncate or delete the other's; and a symbolic link left under that name in the location was followed, overwriting the file it pointed at. Each run now creates a file with a unique hidden name (`.<uuid>.part`) and never opens an existing one. A worker killed half way leaves its `.part` behind: it is safe to delete.

## [2.56.1] - 2026-12-24

A security release; upgrading is strongly recommended. Security advisory:
[GHSA-g34m-2f77-whr2](https://github.com/miguelperezcolom/eventconductor/security/advisories/GHSA-g34m-2f77-whr2)
(who may change or delete a user task's record on the Form executions page).

### Changed

- **Spring Boot 4.2.1** (from 4.2.0), in the libraries and in the standalone apps.
- **Mateu 3.3.2** (from 3.3.0), in the libraries, the standalone apps, the examples and the testbench.
- **The Form executions page offers Edit and Delete to task admins only** (`forms.tasks.admin-roles`), and no
  **New**: a task is created by its process. Everybody else opens a record read-only and works the task on its own
  page (claim, complete, release). The standalone forms app's built-in login now holds the task admin roles
  itself, so it still corrects and deletes records; a user a gateway forwards keeps only the roles their token names.
- **The engine takes the forms engine's answers for USER_TASK steps only**: the forms engine marks its answers
  (`workerId` `eventconductor-forms`), and an answer so marked for any other kind of step is ignored and logged. A task
  admin's correction of a task record keeps which step, form and namespace the task answers.

### Fixed

- **Helm chart: a startup probe for every app that binds Kafka consumers** (orchestrator, forms, rules, test/HTTP/LLM
  workers; also the demo chart's Kafka services). An orchestrator whose container restarted while Kafka was down could
  be killed again before it finished starting: with the broker refusing connections it took about 2 minutes to start
  at the chart's one CPU, past the liveness probe's budget. A new pod was not affected, since its init container waits
  for Kafka. The startup probe allows 5 minutes (`startupProbe.periodSeconds` × `failureThreshold`, overridable per
  app, e.g. `orchestrator.startupProbe`); the liveness probe takes over once it passes.

- **`apps/docker-compose.yml` starts again.** `postgres:latest` had become PostgreSQL 18, whose data directory no
  longer matched the volume, and the Redpanda healthcheck never matched `rpk`'s padded output, so the documented stack
  never came up. PostgreSQL is pinned to 17 and Redpanda to v24.1.7 (one core, 1 GB), the healthcheck reads the padded
  value, the ports are published on `127.0.0.1` only, and `EVENTCONDUCTOR_VERSION` picks the apps' image tag. The same
  pins and loopback ports in `.dev/docker-compose.yml`. A CI smoke test (`compose-smoke.yml`) starts the stack as the
  docs say, on every change to it and weekly.

## [2.56.0] - 2026-12-23

A feature release for long-running business processes. Upgrading is recommended for everyone who runs schedules
with `workflow.persistence=jpa`, waits for messages that can arrive early, or keeps per-key locks. Read the upgrade
notes first: two new workflow migrations and one forms migration run on start, and how a JPA engine treats schedules
missed while it was down has changed. It also carries security fixes; upgrading is strongly recommended. Security
advisories: [GHSA-mcrp-9jf3-xw78](https://github.com/miguelperezcolom/eventconductor/security/advisories/GHSA-mcrp-9jf3-xw78)
(the standalone apps and browser requests from other sites) and
[GHSA-r97j-4wqq-m7f2](https://github.com/miguelperezcolom/eventconductor/security/advisories/GHSA-r97j-4wqq-m7f2) (long number
texts in expressions).

Highlights:

- **`WAIT_FOR_MESSAGE` keeps a message that arrives before it** (`buffer: PT24H`), so an early reply is no longer lost.
- **A retry policy per step, or per step group** (`retryPolicy`: retries, backoff, multiplier, max).
- **Durable schedules**: what each schedule fired last survives a restart on JPA, with `misfire` catch-up and
  `overlap: skip`.
- **A forEach re-plans its iterations when its list changes** (`forEach.itemKey` and an update's `replan`).
- **`processLock.holdOnError`** keeps a failed run's locks until an operator settles it.
- **Process lifecycle CloudEvents**: the engine announces a process that failed, or ended any other way you list.

### Upgrade notes

- **The standalone apps only accept state-changing browser requests from their own or trusted origins** (`403`
  otherwise), with `SECURITY_ENABLED` on or off. Workers, the IDE plugins, scripts and webhooks are not affected, nor
  are the consoles' own pages. A page served from another origin that calls an app's API from the browser (an
  operations portal, a gateway with its own UI) has to be listed in `eventconductor.security.trusted-origins`
  (`SECURITY_TRUSTED_ORIGINS`, Helm `<component>.security.trustedOrigins`); origins in `mateu.cors.allowed-origins`
  are trusted already. On a plain-HTTP install, a proxy that rewrites `Host` has to forward `X-Forwarded-Host` (or
  `Forwarded: host=`). An embedded application with `workflow.message-api.allow-anonymous=true` gets the same rule on
  the engine's API paths. A worker of your own that opens the task stream must not send a `User-Agent` starting with
  `Mozilla/`, and the stream no longer answers `HEAD` (`405`).
- **One new forms migration: `V15`** adds a nullable `layout` column to `form_entity` (how a form is drawn, from the
  `.ui.yaml` next to it). No downtime; existing rows keep `NULL`. Forms: a `*.form.yaml` or `.ecform` without `name`
  and `fields` is now an import error instead of being skipped, and `x.form.yaml` without an `id` is imported as `x`
  (it used to be `x.form`).
- **Two new workflow migrations: `V69` and `V70`.** `V69` creates `buffered_message`, the store of the
  `WAIT_FOR_MESSAGE` buffer. `V70` creates `cron_state`, which keeps what each schedule fired last, and adds three
  nullable columns to `cron_schedule`: `misfire`, `misfire_grace` and `overlap_policy`. Both only add tables, indexes
  and nullable columns, with `IF NOT EXISTS`. They need no downtime and adopt a schema `ddl-auto` already built. Each
  has its MariaDB and Oracle twin in `db/vendor/mariadb/workflow` and `db/vendor/oracle/workflow`, picked from the
  JDBC connection as before. The engine's Flyway applies them on start. If you run with the migrations off and
  manage the schema yourself, apply your database's `V69` and `V70` before you start 2.56.0 (on Oracle, which runs
  with `ddl-auto: none`, nothing else creates them). Without them, no schedule starts a process on JPA (the cron scan
  logs an error every 10 seconds) and a buffered message cannot be kept. MongoDB needs nothing: its collections are
  created on first use. Apart from the forms `V15` above, the forms, rules, credentials, polling and process-index
  schemas do not change.
- **Schedules missed while no node ran are caught up once.** After a restart, a JPA engine now starts the latest
  occurrence that fell due while it was down, where it used to skip them all. A MongoDB engine starts that one
  occurrence too, where it used to start every one it missed. Declare `misfire: skip` on a schedule (or a `cron.yaml`
  entry) to keep the old JPA behaviour, or `misfire: fireAll` for the old MongoDB one. See *Changed*.
- **A number is read from at most 1,000 characters, and exact arithmetic stays within 1,000 digits.** In expressions,
  rules and templates, a text longer than that compared with a number, or used in arithmetic (`-`, `*`, `/`,
  `%`, `<<`, comparisons with a `BigDecimal` or `BigInteger`), is refused as any text that is not a number is
  (`Not a number: …, at most 1000`); a result or a value beyond 1,000 digits before or after the point
  (`1e999999999`) is refused with `Number out of range`. Search attributes do not read such a text as a number.
  Far above any amount, quantity or key; new in this release.
- **Everything else is opt-in.** The buffer, `retryPolicy`, `itemKey`/`replan`, `holdOnError`, `overlap` and the
  lifecycle events change nothing until a definition or a property asks for them.

### Added

- **A form is a `*.form.yaml`, and can be drawn with Mateu.** The IDE plugins open `*.form.yaml` in the form editor and
  validate it, as they do `.ecform`, which is still read. The file only defines the form. How it looks goes in a
  `.ui.yaml` with the same name next to it, a Mateu page that arranges the form's fields in columns, cards, tabs or
  sections; **Draw with Mateu** in both plugins creates it. The form stays the authority on what is asked, and a field
  the drawing leaves out is shown below it. The Maven plugin validates both together. Needs the `V15` forms migration.
  Two changes to know about: a `*.form.yaml` or `.ecform` without `name` and `fields` is now an import error instead of
  being skipped, and `x.form.yaml` without an `id` is now imported as `x`, where it used to be `x.form`.
- **A message that arrives before its wait is no longer lost — when the wait asks for it.** A `WAIT_FOR_MESSAGE`
  declares `buffer: PT24H` (an ISO-8601 duration): a message that matches no waiting step is then kept by message
  name and correlation key (variables encrypted when sensitive) for the longest buffer declared for that name, and
  the step takes the newest one kept for it — once — when it starts waiting or its correlation key moves. Works for
  messages from the REST API, Kafka, MCP, `SEND_MESSAGE` and `onEvent` domain events (the receipt is written when
  the step takes it). `GET /workflow/api/messages/buffered` lists what is kept; expired messages are purged every
  `workflow.messages.buffer.purge-interval`. Stored in memory, in `buffered_message` with `jpa` (Flyway V69, with
  MariaDB and Oracle twins) and in `ec_buffered_message` with `mongo`. Without `buffer` nothing changes.
- **A retry policy per step, or per group.** `retryPolicy: {retries, backoff, multiplier, max}` on a step says how it
  is tried again — a fixed minute between payment attempts, a slow climb to five minutes for a partner that needs
  time to recover — and on a step group it is the default of its steps. Each field comes from the first that
  declares it: the step's policy, the step's `retries`, the group's policy, then `workflow.retry.backoff-*`. Checked
  at import (engine and Maven plugin); not on AGENT steps.
- **Scheduled starts survive a restart, and can skip while the last run is going.** What each schedule fired last
  is now kept in the database in JPA mode too (`cron_state`, migration V70; MongoDB already kept it), so a restart or
  the cron scan moving to another pod goes on from there. A schedule says what to do with the occurrences nobody
  started on time: `misfire: fireOnce` (default — the latest, once), `fireAll` (each, at most 100 per scan) or `skip`,
  an occurrence being missed when a scan sees it later than `misfireGrace` (default `PT1M`). `overlap: skip` leaves an
  occurrence out while the process the schedule started last has not finished. In definitions' `schedules` and in
  `cron.yaml` entries.
- **A forEach follows its list when the list changes.** Give the items a key (`forEach.itemKey`, JEXL over the item)
  and name the step in an update's `replan`: once the update writes its `set`, the items are read again and compared
  by key — iterations of items no longer there are cancelled (a running PROCESS iteration's child is rolled back),
  new items get an iteration, and the others are kept with their item refreshed: a timer or deadline over the item
  is re-rendered, and a PROCESS iteration's child is given its `input` again for the new item. Two items with one key,
  or items that will not evaluate, fail the update and nothing is written. For deposit schedules, stay dates and
  room lists that change with every modification.
- **`processLock.holdOnError`: a failed run keeps its locks until an operator settles it.** By default a process that
  fails lets its locks go and the next process for the key runs on what it left half done. With `holdOnError: true`
  the process keeps them — the process lock and any LOCK it holds — while it waits in `ERROR`, with no lease running
  out; retried or completed by hand it runs on under them, cancelled (or purged) it releases them.
- **The engine announces a failed process.** `workflow.events.lifecycle.destination=<destination>` sends a CloudEvent
  each time a process reaches `ERROR` (`io.eventconductor.process.failed`) or `COMPENSATION_FAILED`
  (`…compensation-failed`) — and, listed in `workflow.events.lifecycle.statuses`, `COMPENSATED`, `COMPLETED` or
  `CANCELLED` — from the outbox of the transition: to the destination's topic in kafka mode, to the
  `ExternalEventPublisher` (and this engine's own triggers) in embedded mode. Keyed by the process id, it names the
  process, its definition and its statuses, never its variables. For alerts, incident queues and failure-handling
  workflows.


### Changed

- **The standalone apps (orchestrator, forms, rules) only accept state-changing browser requests from their own or
  trusted origins**, judged by `Sec-Fetch-Site`, else `Origin`. New `eventconductor.security.trusted-origins` (a
  comma-separated value or a YAML list); an embedded engine can apply the same rule with
  `workflow.security.cross-site-guard.enabled=true` (on by itself with `allow-anonymous`). See *Security defaults →
  Requests a browser sends for another site*.
- **Workflow runner: the debug port answers only a debug client.**
- **Cron: occurrences missed while no node ran are caught up once, not dropped (JPA) or all replayed (MongoDB).**
  Before, a JPA engine skipped what fell due while it was down and a MongoDB one started every missed occurrence.
  Both now follow the schedule's `misfire`, `fireOnce` by default: declare `misfire: skip` for the old JPA behaviour,
  `fireAll` for the old MongoDB one. In a running engine nothing changes: scans run every 10 seconds, well within the
  one-minute grace.
- **Mateu 3.3.0** (from 3.2.0). What it changes in the console:
  - **Lists inside a record read like listings.** The tabs of a process (Steps, Messages, Errors, Variables…) and of a workflow (Schedules, Triggers, Versions) line numbers up at the end, are as tall as their rows instead of filling the window, and no longer repeat the page's breadcrumb.
  - Confirmations keep their wording: every console confirmation names both of its buttons, so Mateu's new "Go back" default does not show.
  - The column chooser of a listing is drawn whole beside the search bar, a date-time field stays in its column, and Back returns to the first page of a listing with its scroll.
  - Nothing changes for the sticky record header or for amounts: no console page has key figures or an `Amount`.
- **The consoles carry the EventConductor mark.** The workflow, forms and rules consoles show it as logo and favicon,
  served at `/images/brand.svg`; an app that ships its own `static/images/brand.svg` puts its brand there instead (the
  series app does, with an invented hotel brand). The previous hardcoded customer logo is gone.

### Fixed

- **Expressions and rules: comparing text with a number reads the text in linear time**, and arithmetic with long
  number texts no longer takes seconds per operator (see the upgrade notes for the new 1,000-character limit).
- **Incidents: a very long error message no longer breaks the incident list**; a credential's host list refuses
  overlong names up front.
- **The graph keeps a usable canvas beside the step properties in a narrow pane.** In a narrow editor split (an IntelliJ
  pane of ~570px) the palette and the properties panel squeezed the canvas to nothing after a palette drop; the panel
  now docks only while the canvas keeps its minimum width, and floats over it otherwise. IntelliJ, the VS Code webview
  and the console share the fix.
- **IntelliJ: one click on Run locally starts one run.** A repeated start is
  dropped (a second start of the same definition within 3 s).
- **A schedule skips its missed occurrences in one jump, not one at a time.** A schedule that missed many
  occurrences (an every-second one after a day without scans, or after the engine clock moved) kept the cron
  scheduler's only thread busy stepping through each of them — minutes after a long gap — and no other schedule
  fired meanwhile. Which occurrences start is unchanged (`misfire: fireOnce`, `skip`; `fireAll` still steps).
- **A message wait whose correlation key moves re-announces its subscription.** When a variable the
  `correlationExpression` reads changed while the step waited, the stored key moved but the routing subscription
  (sharded message routing, the per-shard waiting filter) kept the old one.
- **MongoDB: a task transition no longer fails with "kept changing" when many arrive at once.** Writes to a task
  were conditional on what each writer read, and of several racing writers the last winner tended to win again, so
  one could lose every round until it gave up (a claim then answered "taken" for a task still open). Writers in one
  engine now take turns on the task, and against other engines a loser pauses a short random moment before reading
  again, giving up only after 30 seconds of losing.
- **A forEach iteration's `until`/`deadline` over its item follows a change of process variables.** Re-arming read
  the process variables without the iteration's item, so such a moment could not be recomputed and stayed as it was.
- **Console: a process's Messages, Errors, Operations, Updates and AI usage keep the seconds of their times.** With Mateu 3.3.0 a date-time column is written in the browser's language without seconds, so log lines a second apart showed the same time. They are written as in the Steps tab (`2026-12-22 03:58:52`).
- **Console: the buttons of a record page keep their order** (process, workflow, schedule, event trigger, batch operation and credential pages). They followed the order reflection returned the methods in, which can change from one start of the application to the next.

### Documentation

- **Security.** A new *Security* section in the docs: how to report a vulnerability, which versions get fixes, how
  advisories are published, what CI checks and how to verify a release. The *Secure development lifecycle* page
  maps EventConductor's practices to NIST SSDF (SP 800-218), each marked done, partial or planned. In the
  repository: the assessment and plan (`design/secure-development-lifecycle.md`), a STRIDE template for design notes
  that cross a trust boundary (`design/threat-model-template.md`) and agent rules (`AGENTS.md`).
- **Design note: a business clock and a scale proof.** `doc/design/business-clock-and-500k-waiting.md` proposes
  business clocks: timers and deadlines that run on a business date, which moves only when the business closes its
  day, not at midnight. It also plans a proof that the engine holds 500,000 processes waiting for weeks and wakes
  them on time. It is a proposal: nothing in the engine changes.

### Build

- **CI runs what a change touches.** A first job finds the changed paths. Docs-only pull requests run only the tests
  that read the docs, and the database, example and plugin legs run when their paths change, on `main` or with the
  `full-ci` label. Skipped required checks pass. A newer push cancels the run it supersedes, and CodeQL skips docs-only
  pull requests.
- **The distributed suite (Testcontainers: PostgreSQL and Kafka) runs on a self-hosted runner** for pull requests from
  this repository; pull requests from forks stay on GitHub-hosted runners.
- **Fewer Maven Central rate limits in CI.** All jobs share one Maven repository cache, written only on `main`,
  dependencies come from Google's mirror of Central first, and the download retries work on Maven 3.10.
- **Two tests that failed at random are fixed.** The hold-on-error JPA end-to-end test waits for the lock to be held
  before reaping. The test kit's `LongLivedTest` waited a fixed 31 days. When earlier tests had moved the shared test
  clock to just before a spring-forward, that landed past the run's one-day retention, so it now waits until the
  run's own timer is due.

## [2.55.0] - 2026-12-22

A security and bug-fix release. Upgrading is recommended for everyone; it is strongly recommended if you use the HTTP worker API, stored credentials (`integration-credentials`), namespace isolation with IDE test runs, or flow authorization with the console. Security advisories: https://github.com/miguelperezcolom/eventconductor/security/advisories. Read the upgrade notes first.

### Upgrade notes

- **HTTP workers send the task's `leaseToken` with every reply.** Upgrade HTTP workers (`worker-remote`, the Python SDK, your own) before the engine, or set `workflow.workers.accept-unbound-replies=true` meanwhile. A worker of your own has to send `leaseToken` on every reply, and a task that takes longer than its lease has to heartbeat. A reply without it is `400`; one with another worker's lease is `409 LEASE_LOST`. A Kafka worker of your own has to echo the task's `attempt` in its `TaskStatusChanged` (`WorkerReply` does): a reply without it is no longer taken for a step that was dispatched again (the same property takes such replies meanwhile).
- **Changing where a stored credential is sent needs its secret again.** A script that changes `hosts` or `settings.tokenUri` with `PATCH` has to send `secrets` too. An OAuth2 app's token endpoint cannot be changed while credentials are granted through it.
- **A step group whose `onError` or `onTimeout` names the `START`, or a step every step of the group waits for, is refused.** That step has already run when the group fails, so the failure was swallowed and the process ended `COMPLETED`. Such a definition has to name another step.
- **Step groups whose routes lead into each other** (group `a` routes to a step of group `b`, and `b`, directly or through other groups, to a step of `a`) **are refused.** The second failure reached a group that had already failed, whose steps were cancelled, so it went unhandled. Route one of them outside the cycle.

### Security

- **A worker's reply is only taken from the worker that holds the task.** Over the HTTP worker API a task was answered by its id and attempt, which the processes API shows: any caller of the engine API could complete or fail a step as if it were its worker, past `workflow.security.operations.required-roles` and the reason that completing a step by hand requires, and a worker whose lease had expired could answer over the one that held the task now. Replies must now present the `leaseToken` the task was handed over with (`400` without it, `409 LEASE_LOST` with another one). Over Kafka, a reply that does not say its attempt is no longer taken for a step that was dispatched again, one that names another process than its step's is ignored, and the late injection of a `DYNAMIC` step's abandoned attempt injects nothing. A form task's answer now says which dispatch of the step it was opened for. Refused and ignored replies are logged.
- **Namespace isolation: IDE test runs stay in the namespace their document declares, everywhere.** A test run executes under a private id that no repository holds, so the listings that judge each row by its definition took it for a global one: its incidents (with the error text), its steps in the console, MCP's in-flight list and counts, and correlated messages were open to callers of every namespace, while the process listing hid it from its own. Every surface now judges a run by its own document, and a run whose document is gone is shown only to who sees every namespace. The same goes for the child of an inline `PROCESS` body, which the listings now show to its workflow's namespace. Affects `workflow.security.namespaces.enabled=true` together with `workflow.test-runs.enabled=true`.
- **Credentials: changing where a stored secret is sent needs the secret again.** Whoever could edit a credential could change its `hosts`, or an OAuth2 client's token endpoint, keep the stored secret, and receive it on a server of theirs. Such a change is now refused (`400`) unless the secrets are sent with it, over REST (`PATCH` now takes `secrets`, and `clientSecret` for an app) and in the console; any other change keeps the secret. The hosts of an `oauth2-authorization-code` credential change with another consent (`reauthorize` now takes `hosts`), and an OAuth2 app's token endpoint cannot change while credentials are granted to it (`409`). A client-credentials token cached by another node is no longer used after the credential changes. Affects deployments with a credential store (`workflow.credentials.master-key`).
- **Console: Pause, Resume, Disable and Enable on a workflow's page ask for the grants the workflow requires**, as the MCP tools do. Affects `workflow.security.flow-authorization.enabled=true` and namespace isolation: someone who could open the page, and lacked the role the workflow requires, could stop it.
- **Namespace isolation: starting a process with a business key held by a workflow you may not see no longer names that workflow.**
- **Namespace isolation and flow authorization: the console's step list counts and searches only the steps you may read.** It left the others out of the page but counted them, so a search told how many steps a hidden process had.

### Fixed

- **MongoDB (`workflow.persistence=mongo`): the background jobs that rescue stuck work now run there too.**
  - **An expired lock is passed on.** The lease reaper did not run, so when a node died holding a `LOCK` or a `processLock`, whoever waited for that key waited forever. A waiter whose wake is lost to a fault, on expiry or on an ordinary release, is now woken by the next pass. After the upgrade, locks that are already expired are passed on. **`workflow.lock.lease-ms` (15 minutes by default) now applies on MongoDB, as it does with JPA**: raise it if a critical section can last longer.
  - **`eventconductor.steps.stalled` and `eventconductor.processes.stalled` are measured**, with their warnings in the log. They always read zero before, so an alert on them may fire for work that was already stuck.
  - **Batch operations and the retention purge run on one node at a time.** Each node ran them, so a batch could be applied twice to a process.
  - **A rate-limited task survives its node dying while dispatching it.** It was no longer waiting and never dispatched, and its step stayed PENDING. It is now dispatched again after a minute, so a worker may see it twice.
  - **A start held back by a debounce or a throttle survives its node dying while it is released.** It was taken off the queue before its process was created. The next node now creates it, once.
  - **A definition or task contract deployed, disabled or deleted at one node is seen by the others** within a second. They read them only as they started, so another node went on starting processes of a disabled definition.
  - **Schedules created at two nodes at the same time are all kept**; one write could undo the other.
  - **The `Idempotency-Key` of a synchronous invocation is free again when the node died before creating its process.** Every retry was answered `202` for a process that did not exist. It can be used again a minute later.
- **Work is undone in three cases where it was left done:**
  - another branch reached the `END` while a failed step group was compensating: the compensation in flight (or a compensation's fallback) was cancelled and the rest never ran. It now finishes, as a cleanup.
  - a step completed after its run had ended with a `CONTINUE_AS_NEW`. It is compensated, as after an `END`.
  - *Cancel*, then *Retry*, on a process that had gone on from a timeout by its route ran the timed-out step again beside that route.
- **A `forEach` that runs out of its group's time takes the group's `onTimeout`**, not its `onError`.
- **A migration is refused when the process went on from a failure by a route the target version does not have.** It was accepted, and the old failure then failed the process.
- **A `startPolicy` singleton recognises two more running processes:** one released by a debounce without a business key, and one that continued as new.
- **Retries of a call get the first call's answer in two more cases:** a synchronous invocation whose definition was disabled since, and an update-with-start whose process ended or whose business key another process took over (it started another process). Two synchronous invocations whose values differ only in where a line ends are no longer taken for the same request; if you retry a call with such values across the upgrade, it is refused as a reused key.
- **Two operations answer `409` with the reason:** resuming a process whose agent is under review (it was a `500`), and retrying a failed iteration while its `forEach` still runs (it was accepted and did nothing).
- **The lock dialect is taken from the scheme of the JDBC url when the database is down as the engine starts.** A host or database name containing `h2` or `oracle` selected the wrong one; with `h2` the locks were each node's own, so two nodes could work on one process. Affects several nodes with `workflow.persistence=jpa`.
- **Oracle: an event receipt with a long detail in a non-Latin script is stored**, cut to what the column takes. It was lost.
- **In memory mode, two simultaneous saves with one business key can no longer both hold it.**

## [2.54.1] - 2026-12-21

A bug-fix release. Upgrading is recommended if you run `workflow.mode=embedded` or use locks with `workflow.persistence=jpa`: two faults of the database at the wrong moment could leave a process waiting for ever.

### Changed

- **Mateu 3.2.0** (from 3.1.1). What it changes in the console:
  - **Small grids inside a form are edited in their own rows.** A form field's options (value, label) and the variables and values of a form task are now typed in the grid; "Add row" no longer opens a form beside it. A row added and left empty is dropped on save. The form editor's field list keeps its form, as a field has too many settings for a row.
  - **Confirmations are named after the action.** The confirm button says "Cancel process", "Restart from the beginning" or "Delete" instead of "Yes", and the text says how many records it applies to. A browser test that clicks "Yes" has to click the action's name.
  - The buttons under an editable grid say "Add row" and "Remove row", a search with no hits says so and offers to clear it, and a validation message goes once the form is corrected.
  - While an action runs, the button that was pressed shows a spinner and the rest of the page stays usable. "Migrate instances" also reads "Creating batch…" until its batch is created.
- **Console: cancelling a process says what it does** (the process stops where it is and its live steps are cancelled). The button that declines says "Keep running", here and when cancelling the selected processes.

### Fixed

- **A retry could be lost when the database went away at the moment its backoff elapsed**, leaving its step CREATED and its process RUNNING forever. Affects `workflow.mode=embedded` with every database (PostgreSQL, MariaDB, Oracle, MongoDB); Kafka mode was not affected. The step's release and its dispatch are now stored together, so a fault leaves the retry due and the next scan dispatches it. A process already stuck this way is not repaired by the upgrade.
- **A step or process waiting for a lock could wait forever when the lease expired and the database went away at that moment.** The lock was handed to the waiter and the waiter was woken separately, so a fault in between left it holding the lock without running; the other locks that had expired in the same pass were not passed on either. Both now happen in one transaction per lock, and a lock whose waiter could not be woken is tried again in the next pass. Affects `workflow.persistence=jpa`. A process already stuck this way is not repaired by the upgrade.
- **Credentials console: an `oauth2-authorization-code` credential can be edited.** The form left its app out, so saving any change was refused.
- **Forms console: a form can be created through "New" again.** The form for a new field had no Id input, and a field without an id is refused. The id of a field that already exists is now read-only there; the visual editor still changes it.
- **Processes console: "Retry all matching" and "Cancel all matching" no longer ask for a selected row.** They act on every process the filter matches, so they only need a filter.

## [2.54.0] - 2026-12-21

A security and bug-fix release: the fixes of the second adversarial test campaign. Upgrading is recommended for everyone; it is strongly recommended if you use namespace isolation, git imports, `HTTP_CALL` with connections, the HTTP worker API or sensitive variables.

### Security

- **Event trigger types and `sensitiveVariables` patterns could make matching take exponential time** (denial of service: one event or one variable name could hold the thread that received it). Affects every deployment that lets someone create triggers or deploy definitions. Patterns are now matched in linear time, without a regex.
- **A git import's cleanup could delete files outside its temporary clone.** Affects deployments that import definitions, task contracts, rules or forms from a git repository that someone other than the operator can push to. Symbolic links in the clone are now removed as links, never followed.
- **An inline `oauth2-client-credentials` block used through a connection could send its `${secret:…}` client secret to a token endpoint outside the connection's host** while `workflow.http.allowed-hosts` was empty (the default), contrary to the host binding of inline credentials. Affects `HTTP_CALL` users whose definition authors are not fully trusted. The token endpoint is now held to the same rule as the call (`HTTP_FORBIDDEN_AUTH` otherwise).
- **Namespace isolation: the tasks of an inline child process (`PROCESS` step with an inline body) carried no namespace**, so task inboxes showed them to users of every namespace. Affects `workflow.security.namespaces.enabled=true` (since 2.52.0).
- **Namespace isolation: access to an inline child's processes was not always judged by the workflow that declares it**, so a deployer of another namespace could gain access to them. Affects namespace isolation users (since 2.52.0). The declaring workflow now always decides, and a deployment whose id collides with an inline child is refused (409).
- **Namespace isolation: events injected through `POST /workflow/api/events/{destination}` and the MCP tool `publishInboundEvent` were not judged for their caller**: they could start trigger-bound workflows and complete `onEvent` waits in other namespaces, and the receipts named them. Affects namespace isolation users (since 2.52.0). Events from brokers and webhooks are unchanged.
- **Namespace isolation: the HTTP worker API served callers limited to some namespaces as workers**, handing them (and letting them answer) the tasks of every namespace. Affects `workflow.workers.http.enabled=true` together with namespace isolation (since 2.52.0). Such callers now get 403; worker credentials, the engine API key and `namespace:*` callers are served as before.
- **Namespace isolation: a test run of a document declaring a namespace could be read and operated by callers outside it.** Affects `workflow.test-runs.enabled=true` with namespace isolation (since 2.52.0). Known limitation: process listings still show the run's row (id, key, status).
- **Sensitive variables: the items of a sensitive list were stored in clear in each `forEach` iteration.** Affects definitions that iterate over a variable listed in `sensitiveVariables`, on every store. The item variable of such a `forEach` is now sealed too; rows written before the upgrade are not re-sealed.
- **Known limitation, not fixed in this release:** a stored credential's `hosts` (or an OAuth2 credential's token endpoint) can be changed through the credentials API while its sealed secrets are kept. Restrict who may call `/workflow/api/credentials` to operators who may also read those secrets.

### Changed

- **The handling of a failure that happens while its process is paused (step-group recovery, saga compensation, branch cleanup) is held until the process is resumed**, and runs then. Before, it ran at once under the pause.
- **A definition whose `onTimeout` routes form a cycle (a step timing out to another that times out back to it) is refused** at validation and deployment.
- **With namespace isolation on, an event injected through the REST events door or MCP reaches only the workflows of namespaces its caller is granted** (or workflows with no namespace); an unidentified, API-key-only caller reaches only workflows without a namespace.
- **With namespace isolation on, a caller limited to some namespaces gets 403 from the HTTP worker API.** Use a worker credential, the engine API key or a `namespace:*` grant for workers.
- **Deploying a definition whose id is that of an inline child (`<workflow>.<step>`) is refused (409).**
- **Mateu 3.1.1** (from 3.0.27), a security and correctness release. What it changes for the console: the bulk actions of the Steps, Polling and form-task listings now act on the selected rows as stored, read again by id, not as the browser posted them. A row the caller may no longer read is left out. EventConductor has no exports, uploads, `@EyesOnly` fields or REST sources, so the other changes in Mateu's list do not apply. The demo shell stays on 3.0-beta.51 (it signs in through `@KeycloakSecured`).
- **Test worker: an override's variables and log lines are typed in the grids' own rows.** "+" adds a row to fill in instead of opening a form beside the grid, as the console's variable grids have done since 2.53.1. Empty rows are left out, and a log line typed with no type is an Info line. Saving refuses a value with no name or a log line with no message instead of keeping it.
- The form editor's field list keeps its form beside the grid: a field has too many settings to edit in a row. The read-only variable grids of a received task and of the `Process` aggregate drop a `@MasterDetail` that opened nothing.

### Fixed

- **A step failing while its process was paused started the saga rollback at once**, on a process that still read PAUSED; it now runs on resume.
- **A step group that failed during a pause could be left unrecovered for good** after the resume (process stuck RUNNING).
- **A flow ending on a step that repeats or loops back, with no END, was completed after the first pass** while the loop went on.
- **Completing by hand a TIMEOUT step whose `onTimeout` route the flow had already taken opened its normal path beside the route.** Refused with 409, as a retry already was.
- **A batch operation with a variable without a value was a 500**; it is now a 400.
- **`onTimeout` routes leading back to the step that started them were accepted**, and the process ended COMPLETED with both steps TIMEOUT (see *Changed*).
- **With namespace isolation on, the process listing dropped its `startedBy` filter** and listed everybody's processes.
- **Memory and MongoDB stores: the process text search matched the word "null" on processes without a business key**, and the default listing had no tie-break on the id (rows could swap between pages).

## [2.53.1] - 2026-12-20

### Changed

- **Console: variables are typed in the grid's own rows.** In New process, schedules, event triggers, Set variables and Complete step, "+" adds a row to fill in instead of opening a form beside the grid, which did not fit a phone. Empty rows are left out, and a value with no name is refused instead of dropped.

### Fixed

- **Embedded mode: an update the caller was told was accepted (202) could be lost to a database fault.** It is applied off the request thread, and a dropped connection or a restarting database while it was applied left it `REQUESTED` for good: only a busy process was tried again, three times at once. Any failure is now tried again with growing waits, about 90 s in all; applying stays idempotent. Found by the nightly chaos campaign on embedded MariaDB and MongoDB.
- **An embedded app with `rule-runtime` did not run its RULE steps.** Nothing served the `evaluate-rule` task, and the documented way out, an `EmbeddedTaskExecutor` of the application's own, stopped every other `TaskRegistration`. `rule-runtime` now registers the task on `worker-embedded`. An application's own `evaluate-rule` registration wins over it, and `rules.embedded-worker.enabled=false` turns it off.
- **A TRANSFORM read a variable holding a JSON object as text.** `${booking.guest}` rendered null and the step went to ERROR, while the same expression worked in a step's input mapping. Both now read it as structure.
- **Embedded mode: an operator's command that met the engine working on the same process failed.** Completing a step by hand, cancelling, retrying, pausing… ran on the caller's thread, and a lost race for the process came back as an error. It is now tried again a few times, as Kafka mode does by redelivering it.
- **MongoDB: a step stored as failed while the database went away could leave its process RUNNING forever.** A save wrote the step, then its events to the outbox as a second write, with no transaction around them. When the database became unreachable in between, the step stayed ERROR but its failure was never handled: no retry, no step-group recovery, no rollback. A resent report found the step already failed and was dropped. A save now writes its events in the same document as the state (one atomic write) and moves them to the outbox right after. Events whose move failed are moved by the outbox relay once the database is back. A save that fails no longer leaves its unsaved change visible to later reads in the same JVM.
- **Graph: a TIMER declared in milliseconds shows its duration as a time** (`10m`, not `600000`).
- **Graph: a task card's title no longer runs under the glyph in its corner.** A title that does not fit ends in "…"; the hover card shows it whole.
- **Editor: drawing an "On timeout" connection keeps the step's deadline, and a drawn "Loop back" is valid.**

## [2.53.0] - 2026-12-19

### Security

- **A workflow's `requiredScopes`/`requiredRoles` are enforced again for imported and JPA-stored definitions.** Since flow authorization was enforced (2.10.0) and up to 2.52.0, a definition's own `requiredScopes` and `requiredRoles` were lost on the way in, so with `workflow.security.flow-authorization.enabled=true` anyone could start its processes (REST, console *New*, MCP, creation events, synchronous invocations, triggers) and read its test runs. Two losses: every file import rebuilt the definition without them — classpath (`workflows/`, memory and JPA), directory and git imports (with or without an `id`) — and the JPA row had no column for them, so on JPA no definition kept them however it was created. Only definitions created over the API or the editor in `workflow.persistence=memory` were enforced. Step-level requirements, namespace isolation and forms were not affected. Both are fixed: the importers keep them, and they are stored in `workflow_definition_entity.required_scopes_json`/`required_roles_json` (Flyway `V67`, MariaDB and Oracle too). On upgrade: directory and git imports restore them at their next run (they save every file); the classpath import, which never overwrites a stored definition, restores the requirements its file declares when the stored one has none (logged as a warning); and a JPA row stored before `V67` (both columns empty) takes them from its latest recorded version, which covers definitions created over the API. A definition created or edited over the API or the editor on JPA after its last version was recorded may still be open: check the definitions you restrict after upgrading.
- **Browser security headers by default.** Every EventConductor web application (engine, consoles, forms app) now sends a `Content-Security-Policy` that allows no inline or `eval`'d script (script origins: the application itself plus the `https://` modules registered under `forms.web-components`, so registered web components keep loading), `frame-ancestors 'self'` and `X-Frame-Options: SAMEORIGIN`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, a `Permissions-Policy` that turns off camera, microphone, geolocation, payment, USB and motion sensors, `Cross-Origin-Opener-Policy: same-origin` and `Cross-Origin-Resource-Policy: same-site`, with or without Spring Security. A header the application sets itself wins. Each one is configurable, or off, under `workflow.security.headers.*` (see *Configuration › HTTP security*). The weekly ZAP baseline now fails if any of them goes missing.
- **An event's claim of who it is for is never believed on its own word.** An unsigned authcontext from an unlisted source, or one whose `ecauth` signature does not verify, leaves the triggered process running as `system`; a producer not trusted to assert users vouches only for itself (`producer:<name>`), and an upstream creation request's `onBehalfOf` is dropped unless a trusted producer signed it.
- **A user's token is never sent where the definition alone chooses.** An `on-behalf-of` token goes through a connection, to a named profile's `hosts`, or to an absolute URL only when `workflow.http.allowed-hosts` is set (`HTTP_FORBIDDEN_AUTH` otherwise); a process with no user initiator gets no token (`HTTP_NO_INITIATOR`, `NoInitiatorException`); the engine exchanges only for `allowed-audiences` and only for a task whose assertion it signed. Claims an initiator carries can never overwrite the initiator token's registered claims (`sub`, `iss`, …).
- **A forged, altered or replayed task is not run.** Under `enforce`, a task that is unsigned, signed by another key, expired, for another topic or task, or whose variables or initiator differ from what the engine signed fails with `[non-retryable] TASK_ASSERTION_INVALID: <reason>` and its handler never runs; a task a worker already finished that arrives again with the same assertion is not run again.
- **The initiator comes only from a verified credential.** A creation request's `caller` on a Kafka topic is replaced by the identity its signed envelope establishes; under `enforce`, an unsigned, forged, expired, replayed, misaddressed or tampered command is parked on the dead-letter topic with the reason and never processed, and an untrusted producer asserting a user is refused. A bearer token the engine is configured to verify and that fails is 401, never read as anonymous. Internal topics are documented as broker-ACL/mTLS territory. Threat model: spoofing rows in *Secure development lifecycle › Security context*.
- **The caller's token claims are dropped at the door unless allowed.** Callers now carry the scalar claims of their token or OIDC login only as far as the allow-list `workflow.security.context.claims` (empty by default). What is not listed never reaches a creation request on a topic, the outbox or a process. Threat model: a new *Security context* section in *Secure development lifecycle*.
- **A documented secure development lifecycle.** A new docs page, *Secure development lifecycle*, sets out the security requirements for a change, a STRIDE threat model of the engine, REST API, workers, consoles, MCP, forms, connectors and webhooks (each threat with its mitigation in the code, or marked open), the review checklist for security-sensitive pull requests (also in the pull request template), the checks CI runs and the release checklist. `SECURITY.md` now states response targets: a fixed release within 7 days for critical, 30 for high and 90 for medium issues. Every pull request now runs a dependency review, which refuses new dependencies with high or critical vulnerabilities or a licence outside the allow-list. An OpenSSF Scorecard runs weekly, and its badge is in the README.
- **Signed images, build provenance and SBOMs for every release.** From this release on, *Build and publish* attaches CycloneDX SBOMs to the GitHub Release: one for the Maven artifacts and one per Docker image. It also signs each pushed image with cosign in keyless mode (bound to the release workflow's identity and logged in Rekor), and records SLSA build provenance for the images, for the jars published to Maven Central and for the jars attached to the release. The image part runs as a separate job, so it can be re-run without publishing again. A new docs page, *Verifying a release*, shows how to check each of these with `cosign verify`, `gh attestation verify` and `trivy sbom`.
- **A weekly dynamic scan.** An OWASP ZAP baseline runs every week, and on demand, against the series app running in CI. It checks every page passively for security headers, cookie flags and information leaks. The findings that are accepted are listed in `.zap/rules.tsv`, each with its reason, and a rule marked `FAIL` there fails the run.
- **Namespace isolation and flow authorization were only enforced by the process API.** With `workflow.security.namespaces.enabled` (or flow authorization) on, a caller outside a namespace could still start and read synchronous invocations, send updates, create and run schedules and triggers, read incidents, count processes through a batch, read or cancel anyone's batch, read analytics and operate through most MCP process tools. The rule lived in `ProcessOperationsService`; it is now one component (`ProcessAccess`) that every service, MCP tool and console page asks, on writes and reads. A call with no identifiable caller holds no grant.
- **A message could complete a wait in a process of another namespace.** Under isolation the door now records the sender, and correlation delivers the message only to waits in a namespace that sender is granted. Nothing changes with isolation off.
- **MCP tools read logs and retried, restarted, paused or resumed processes without authorization.** They now go through the same operations as the REST API, for the caller of the MCP session.
- **A creation record naming any `parentStepExecutionId` skipped `requiredRoles`.** The claim is now verified: the PROCESS step of a live parent, its child key and its child workflow.
- **The engine exchanged a token for any unexpired task assertion.** A task that has ended now gets 409 `TASK_FINISHED`.
- **A process variable could decide who a human task was for, which form it showed or which rule a RULE step ran.** The engine passes those to a task in variables of its own (`__task`, `formId`, `ruleId`, `__http`, `__llm`, `__agent`, `__event`, `__escalations`), added after the process's, and consumers read the first of a name — so whoever could start a process or answer a task with a variable of that name chose them. Names starting with `__` are now reserved: dropped from everything a process is given, refused (400) to operators' set-variables / complete-step / batches, and every consumer reads the engine's value.
- **The task page, Form Executions and the MCP tools `listFormExecutions` / `getFormExecution` showed tasks — variables and submitted values included — to callers who may not see them.** Only the inbox and the REST API applied a task's visibility and its form's `requiredRoles` / `requiredScopes`. All of them now go through the same check; a task you may not see reads as not offered or not found.
- **A task could be completed with an answer its form does not allow.** Only `required` was checked on the server; a value of the wrong `dataType` or outside the field's `options` was accepted from anything but the widget. Every answer is now checked against its field (400 over REST, a message in the console).
- **A task whose form is not in the catalogue was completed with no answers and no check of who answered.** It is now refused (409) with the form's name and stays open; its page says which form is missing instead of failing.
- **A variable written right after a `$` in a form's display text reached the renderer as an expression.** The text was escaped piece by piece; it is now escaped whole after substitution.
- **One expression could keep a thread busy for minutes or take the heap.** `map` over nested ranges, `sum(1..2000000000)`, `'x'.repeat(…)` and a backtracking `matches` were bounded by nothing. Every evaluation (guards, templates, rules, trigger filters) now has a work budget of steps, text and CPU time (`eventconductor.expression.max-*`), methods on values are an allowlist, and regex methods run on RE2.
- **A lambda inside a backtick string escaped the recursion check.** Interpolated strings are now refused at validation.
- **A variable in an `HTTP_CALL` `path` or `url` could reach another resource.** The value was inserted as text, so `../admin?x=` changed the request made with the connection's credential. Values are now percent-encoded as one segment, `.`/`..` fail the step, and the worker refuses a connection request that leaves its base URL. Connector operations and polling triggers are covered too.
- **A captured signed webhook resent under another id was a new event.** The id came from an unsigned header. It is now the SHA-256 of what was signed; generic endpoints gain `subject-pointer` and `timestamp-header`/`timestamp-tolerance`.
- **Tokens naming unknown key ids made the engine fetch the issuer's JWKS each time.** The early refetch is now paced to once per 10 s.
- **A signed token of another kind could be offered as a message envelope.** `EnvelopeVerifier` now requires `typ: ec-envelope+jwt`. The per-process replay cache is documented as a limit.
- **An HTTP_CALL failure could quote a header value.** When a header was refused by the HTTP client, the failure reason carried the JDK's message, which includes the value (possibly a credential). The reason now names the header only.
- **Changing only a definition's `requiredScopes` / `requiredRoles` (or `maxSteps`) did not record a new version.** The content hash left them out, so the version history could not show when who-may-start-it changed. They are now part of the hash; a version recorded before with the same values is recognised, so upgrading mints nothing.
- **A caller could start a process under the key `parent:<stepExecutionId>` and have a PROCESS step adopt it as its child, so the real child never started and the step waited forever.** The `parent:` key namespace is now reserved and refused at REST, MCP, the Java API, the console, synchronous invocation, update-with-start, event triggers and the upstream channel (except for the named step's own child).

### Added

- **The chaos campaign, in the repository and in CI.** `modules/workflow-chaos` starts the system in Docker. It covers embedded mode on H2, PostgreSQL, MariaDB, Oracle and MongoDB, and kafka mode on PostgreSQL, MariaDB and Oracle, each with a `-secure` twin: inbound commands enforced, task signing and assertions, Keycloak bearer starts and on-behalf-of token exchange. Every worker transport runs at once (in-process, Kafka, Java long-poll, SSE and gRPC, Python long-poll). The campaign drives a workload with every step type, injects seeded faults (engines, databases, brokers and workers killed, paused or frozen; Toxiproxy network faults and latency), and checks every process against its prediction. `scripts/chaos/run.sh --cell <cell> --seed <n>` replays any run. CI runs a smoke on pull requests (informational), the full matrix nightly with the seed printed and an issue on failure, and a weekly soak. A release now needs the latest nightly on `main` to have passed. See *Quality and Testing*, including the 2.53 campaign report.

- **MongoDB as the engine's storage (`workflow.persistence=mongo`).** Embedded mode can keep its state in MongoDB: processes, steps, logs, resources, locks, flow control, rate limits, updates, synchronous invocations, batch operations, AI usage, cron schedules and triggers, event receipts, retention and the process index, each a collection with the indexes its queries need, created at startup. It behaves as memory mode does — the whole memory-mode end-to-end suite runs on MongoDB in CI — and is durable and shared: every domain event goes through an outbox collection and is delivered again after a crash (at least once), a business key's holder and idempotency keys are unique indexes, and lease documents keep nodes off each other's processes, locks and cron occurrences. Sensitive variables are sealed as in JPA mode. Add `spring-boot-starter-data-mongodb` and `spring.mongodb.uri`; a standalone server is enough. Also kept there: definitions and task contracts deployed through the API, the editor or an import (the latest version of each; the classpath's are read at every start), the HTTP workers' task queue (shared by nodes, across restarts), polling triggers' state and credentials/OAuth2 apps (`workflow.poll.persistence` / `workflow.credentials.persistence`: `auto` or `mongo`). Forms and rules can be stored in MongoDB too, with `forms.persistence=mongo` and `rules.persistence=mongo`. Not covered: the distributed mode (`workflow.mode=kafka` needs one relational transaction per command — kept on `jpa` by design), a definition's version history, and analytics rollups (analytics are computed from the stores, as in memory mode). See *Configuration › MongoDB*.
- **Token exchange from any worker.** The Python SDK's `Task.token_for(audience, *scopes)` (engine-mediated, `NoInitiatorError` when there is no user), and the HTTP recipe for any language (`POST /workflow/api/workers/token-exchange` with the task's `assertion`), so remote and non-Java workers (agents calling tools) act on behalf of the process initiator.
- **Who a process runs for: the initiator.** Every process records the identity of whoever started it: `type` (`user`, `system` or `service`), `subject`, the `roles` and `scopes` held then, and only the claims `workflow.security.context.claims` names (default none). It is captured from the caller the engine identified at REST, the console, MCP and synchronous invocation. Sub-processes, CONTINUE_AS_NEW runs and test runs inherit it; cron starts run as `system`. It is never a token: the engine stores, queues and forwards no bearer token. Every dispatched task carries it, and a handler reads it as `TaskContext.initiator()` on every transport: embedded, Kafka, HTTP (`initiator` on `/activate` and the SSE stream), gRPC (`Task.initiator_json`) and the Python SDK (`Task.initiator`). REST (`initiator` on the process view), MCP (`getProcessDetails`) and the console (*Started by*) show it. The REST, MCP and console listings filter by `startedBy`. The step a person completed records them as its `actor` (`user:<subject>`). Stored as `process_entity.initiator_json` and `step_execution_entity.actor` (workflow Flyway `V68`, PostgreSQL, MariaDB and Oracle). Design: `design/security-context.md`.
- **CloudEvents authcontext on `PUBLISH_EVENT` and event triggers.** A published event carries the process's initiator as the CloudEvents authcontext extension (`authtype`, `authid`), signed as `ecauth` when the sender signs (`workflow.security.signing.enabled`); the embedded loopback carries the same. A process an event trigger starts runs for that identity when the signature verifies against a registered producer (`workflow.security.inbound.producers.*`) or the event's source is listed in `workflow.events.trusted-authcontext-sources`; otherwise as `system`, as before. The webhook gateway marks its events `service_account` `webhook:<endpoint>`.
- **Tokens on behalf of the initiator: `TaskContext.tokenFor` and `HTTP_CALL` `on-behalf-of`.** `ctx.tokenFor(audience, scopes...)` returns an access token for the user the process runs for, by OAuth 2.0 Token Exchange (RFC 8693): the subject token is the engine's signed initiator token (`iss` the engine, `sub` the user, `aud` the identity provider), the asking client is the actor. `eventconductor.worker.token-exchange.mode=direct` exchanges it with the worker's own client (`token-uri`, `client-id`, `client-secret`; the engine sends `initiatorToken` with every task of a user's process when `workflow.security.initiator-tokens.enabled`, `.audience`, `.ttl`); `mode=engine` asks the engine (`POST /workflow/api/workers/token-exchange` with the task's assertion; engine side `workflow.security.token-exchange.token-uri|client-id|client-secret|allowed-audiences`), which embedded workers use in process. `HTTP_CALL` `auth: { type: on-behalf-of, audience, scope }` uses the same exchange. Cached in memory until shortly before expiry, never stored. HTTP `/activate` and the SSE stream carry `initiatorToken`, gRPC `Task.initiator_token`, the Python SDK `Task.initiator_token`. Keycloak setup in *Security defaults*.
- **Workers can check that a task is real, on every transport.** Every task the engine dispatches carries an `assertion`: a JWS it signs over the task (id, process, step, definition, attempt, initiator and a digest of the variables), for the task's topic (`aud`), short lived (`workflow.security.task-assertions.ttl`, `24h`; on by default with `workflow.security.task-assertions.enabled`). Embedded and Kafka tasks are signed when dispatched, HTTP/SSE (`assertion` on `/activate`) and gRPC (`Task.assertion`) tasks again when leased. The Java SDK verifies it before the handler runs with `eventconductor.worker.task-assertions.mode` = `off` (default) / `warn` / `enforce`, `jwks-uri` (a remote worker defaults to its engine's, an embedded one uses the engine's keys), `issuer`, `audiences`; the Python SDK exposes `Task.assertion`.
- **Every inbound command is authenticated, whatever the channel.** *HTTP:* with `workflow.security.jwt.issuer-uri` (or `jwk-set-uri`, `audiences`, `clock-skew`) the engine verifies bearer tokens itself on `/workflow/api/**` and MCP — no gateway, no Spring Security; a token that verifies is the caller and passes the API's door, one that does not is 401 with the reason, never an anonymous caller. *Kafka:* messages on the command topics (`upstream`, `upstream-<shard>`, `messages`) may carry a producer-signed envelope (`ec-auth` header: a JWS over the message's digest, `aud`, `exp`, `jti`) and the engine checks it per topic with `workflow.security.inbound.mode` / `topics.<topic>.mode` = `off` (default) / `warn` / `enforce`; producers are registered under `workflow.security.inbound.producers.<name>` (`jwks-uri` or `public-keys`, `trusted-to-assert-users`). Every EventConductor component signs with `workflow.security.signing.enabled=true` (worker-kafka replies, forms completions, the engine's own publishers), with keys from `workflow.security.signing.keys` published at `/workflow/.well-known/jwks.json`. A message that passes runs as the user token it carried (verified, with `user-token-grace`), the user a trusted producer asserted, or the producer as `service` `producer:<name>`.
- **MariaDB, with migrations and tests.** Every engine now ships MariaDB migrations of its own (`db/vendor/mariadb/<engine>`: a baseline with the schema PostgreSQL had reached, then each new migration for both), chosen from the JDBC connection with nothing to configure. CI runs the persistence contract tests (lock dialect, outbox claims, HTTP task queue, serialization locks, listing, search and batches, analytics, retention, updates, sensitive variables, the task inbox, the process index, credentials), a schema-parity check against PostgreSQL and the whole JPA end-to-end suite (114 tests) on MariaDB 11.4. Needs `flyway-mysql`, the MariaDB driver and `READ COMMITTED` (`spring.datasource.hikari.transaction-isolation=TRANSACTION_READ_COMMITTED`; the engine warns otherwise). A schema built by `ddl-auto`, the advice until now, is adopted when the migrations are turned on. The standalone images carry the driver and Flyway's MariaDB support and run `READ COMMITTED` (`DB_TRANSACTION_ISOLATION`). MySQL is refused with a message. See *Configuration › MariaDB*.
- **Forms: headers, paragraphs, Markdown, quotes, notices, dividers, images and web components.** A form's `fields` list can now hold display elements beside its questions: an entry with `element: header|paragraph|markdown|quote|notice|divider|image|component` is shown, never asked (never submitted, never a process variable, never required). `${name}` in its text shows the task's process variable, always as text. A `component` renders a custom element only when the operator registered its module under `forms.web-components.<tag>`: a definition never chooses a script, and the schema refuses `on…`, `style`, `src`, `href`, `import` and the other attributes that load or run code. The task page, the inbox and the visual form editor (*Add element*, per-kind properties, live preview) show them; JPA stores them in `field_entity.display_element` (forms Flyway `V11`).
- **Oracle, with migrations and tests.** Every engine now ships Oracle migrations of its own (`db/vendor/oracle/<engine>`), generated from the PostgreSQL schema like MariaDB's, written to run on 19c+ and to adopt a schema `ddl-auto` built. Tested on Oracle 23ai Free: every persistence contract, the DBMS_LOCK dialect, the lock service, the HTTP task queue, the task inbox, the process-index stores, the credential stores, schema parity with PostgreSQL, and the whole JPA end-to-end suite in CI. The standalone apps carry Oracle's Flyway module; the driver is not redistributed (its licence), so they now start through Spring Boot's `PropertiesLauncher` and pick it up from `LOADER_PATH`. Run with `ddl-auto: none` (the migrations own the schema; Hibernate does not take its `TEXT` mappings for CLOB). See *Configuration › Database › Oracle* for the grants.
- **Forms: badges, cards and entries side by side.** `element: badge` (a short label in a notice's tones) and `element: card` (title `label`, subtitle `description`, Markdown body `text`). Any entry may name a `row`: consecutive entries with the same row are shown side by side and wrap on a narrow screen. Stored as `field_entity.layout_row` (forms Flyway `V12`). The visual editor has both, and *Row* on every entry.
- **Forms: web components that answer.** A `component` with `answer: true` answers like an input field: it receives the current answer in its `value` attribute and reports a new one with a `value-changed` event (`detail.value`); the value is submitted under the entry's id. It may have a `label`, `description`, `required`, a `dataType` and `options`, and what it reports is checked on the server like any submitted value — refused (400 over REST, a message in the console) when it is not a valid `dataType` or not one of its `options`. The operator's registry and the attribute filtering stay as they were.
- **Forms: process variables in an image's url.** `${name}` in an `image`'s `src` is replaced by the variable, URL-encoded; the address must then be relative to the server or https, or a warning is shown instead: a variable fills a part of the address, never the host or the scheme.
- **The visual form editor is in the console again.** A form definition's detail has *Visual editor* and the list *New in visual editor*; the editor says above the canvas that a form imported from git or a directory is replaced by the next import of its file. A `${name}` in a definition now reaches the editor as written (the console's renderer no longer tries to interpolate it).

### Changed

- **Oracle: the engine refuses to start without `EXECUTE` on `SYS.DBMS_LOCK`.** Without the documented grant, every lock call failed (`PLS-00201`), so the API accepted processes and nothing ever ran them, while the schedulers logged an error on every pass. At startup the Oracle lock dialect now takes and releases one lock, and a missing grant fails the start with a message that prints the `GRANT EXECUTE ON SYS.DBMS_LOCK TO <user>;` to run. Found by the pre-2.53 chaos campaign.
- **MongoDB: the engine writes with `w:majority, j:true` by default.** It used the driver's default (`w:1`, no journal), so a mongod killed within the journal's commit interval could lose a start, completion or message the engine had already acknowledged. A write concern in the connection string (`?w=…`, `?journal=…`) still wins. Found by the pre-2.53 chaos campaign.
- **The unused Kafka Streams binder is gone** from `workflow-engine`, `rule-engine` and `forms-engine`. Nothing used Kafka Streams, but its health indicator hung `/actuator/health` after broker faults (every Tomcat thread parked in `KafkaStreamsBinderHealthIndicator`), so an orchestrator never became ready again. Found by the pre-2.53 chaos campaign.
- **Expressions are stricter.** A method that is not on the allowlist fails the expression instead of reading as null; guards cannot assign; `matches`, `replaceAll`, `replaceFirst` and `split` run on RE2, which has no backreferences or lookaround; backtick-interpolated strings are refused at validation; one evaluation may cost at most 1,000,000 steps, 16 MiB of text and 2 s of CPU (`eventconductor.expression.max-steps|max-text|max-millis`).
- **`'12D' == 12` is false,** in guards as in rules: a text is a number only when it is written as one. Decimal facts in rules are `BigDecimal`.
- **A `${}` value in an `HTTP_CALL` `path` or `url` is one percent-encoded segment.** A variable holding `a/b` no longer spans two segments (use a leading `url` expression, or `urlEncode` the pieces), and a value of `.` or `..` fails the step.
- **The event id of a signed webhook is the SHA-256 of what was signed,** not the sender's header. Two deliveries with identical bodies on a signed generic endpoint are one event unless `timestamp-header` is set; during a rolling upgrade a redelivery first received under the old id is seen once more.
- **A message envelope must carry `typ: ec-envelope+jwt`.** The documentation already required it and the engine's own signers set it; a producer that omitted it is refused.
- **Variable names starting with `__` are the engine's.** They are dropped from start data, worker results, messages and child outputs, and refused (400) on set-variables, complete-step and batches.
- **Retry, restart and step retry answer 409 while a saga is rolling back and after it has;** cancel answers 409 on COMPENSATED and COMPENSATION_FAILED, and cancelling a rollback ends COMPENSATION_FAILED. A parent PROCESS step hears of a failed child when its rollback ends, not when it fails.
- **A PROCESS step whose child definition is missing, disabled or archived fails the step** (the process ends ERROR) instead of waiting, or throwing through the start.
- **Completing a human task is checked on the server:** 400 for an answer of the wrong `dataType` or outside `options`, 409 when the task's form is not in the catalogue. The memory and MongoDB form stores refuse forms the schema refuses, as JPA did.
- **With namespace isolation or flow authorization on, every door applies them,** so calls that used to pass now answer 403 or 404: synchronous invocations, schedules, triggers, incidents, batches, analytics, the forms and engine MCP tools and the console pages. A service call with no identifiable caller holds no grant. `SyncInvocationService.find`/`findByKey` take the caller (a source-incompatible change for Java callers).
- **The engine-mediated token exchange answers 409 `TASK_FINISHED`** for a task that has ended.
- **A worker reply the engine cannot accept fails the step** with `WORKER_REPLY_REJECTED` (HTTP workers get 422) instead of being redelivered; an HTTP task is given up after `workflow.workers.http.max-deliveries` deliveries (default 100); a gRPC worker message is limited by `eventconductor.worker.remote.grpc.max-message-size` (16 MB).
- **Definitions are validated by every store,** memory and MongoDB included, and classpath definitions too: a definition that only JPA used to refuse is now refused everywhere. Two files declaring one id are an error.
- **Embedded mode with memory persistence dispatches through a queue per thread.** A dispatch made from inside a worker's callback returns before the dispatched worker runs.
- **The business-key prefix `parent:` is reserved** for the children of PROCESS steps and refused at every door; names and values holding a NUL character are refused (400).
- **The forms engine handles its Kafka events on the consumer thread.** A failing event is redelivered and dead-lettered instead of logged and dropped.

### Fixed

- **A deadlock while writing a process's trace lost the event that ended it.** The trace reads the process's steps, and that read flushes the transaction's pending writes. A deadlock there was logged as a failed trace and ignored, although the database had rolled the transaction back: the event then failed on a duplicate business key and was parked as defective, and a process continuing as new stayed `RUNNING` for good (seen on MariaDB by the chaos nightly). Secondary work (traces, AI usage, initiator and sensitive-variable lookups) now lets such a failure through, and the event is retried.
- **A broker outage dead-lettered operators' commands.** Cancelling a process and completing a step by hand both tell the step's worker to stop, by publishing downstream from inside the command's handler. During a broker outage, the publish failed in either of two ways: the downstream binding could not be created ("Dispatcher has no subscribers"), or the broker refused the send. Neither failure was classified as retryable, so the command itself was parked on the dead-letter topic as if it were defective. Both are now retried, as are Kafka's own retriable client errors. The pre-2.53 chaos campaign's soak parked a `ProcessCancellationRequested` and a `CompleteStepManuallyRequested` this way.
- **A process started through the API could be left PENDING forever.** Saving a process wrote its row and then the outbox rows of its events. Through the API (REST, MCP, the console), nothing wrapped the two writes in a transaction, so each committed by itself. A database that went away between them left a new process that nothing would ever drive. It stayed PENDING with every step CREATED, and retrying the start returned that same stuck process. The row and its outbox rows now commit together, for processes and for step executions. Starts and transitions from upstream events already ran in their consumer's transaction. The pre-2.53 chaos campaign found this in its 60-minute soak.
- **A timed-out step's retry could be dropped by a Kafka worker.** The cancellation of the attempt that timed out was remembered by step execution id. If it reached a worker that was not running that attempt, the retry (the same id) was later claimed as cancelled and never started. The step then waited out its timeout again and spent another retry, so a step with retries could end in ERROR without ever being retried. `TaskCancellationRequested` now carries the `attempt` it cancels (optional on the wire). `CancelledTasks` and the worker runtime only cancel that attempt or an earlier one. A cancellation without an attempt, from an older engine, still cancels every attempt. The pre-2.53 chaos campaign found this on kafka-mariadb.
- **A compensation or group fallback with `retries` was never retried.** The retry was scheduled and the step was released, but it was never dispatched again, because while a process is failed the step-over starts nothing. As a result, a saga whose compensation failed ended in ERROR instead of COMPENSATION_FAILED. A saga whose compensation failed once and then worked never finished. The pre-2.53 chaos campaign found this.
- **Token exchange against Keycloak was refused for every user.** Keycloak's external token exchange refuses a subject token without a `typ` claim in its payload (`400 invalid_token: token type not supported`), and the engine's initiator token had none. So every `HTTP_CALL` `on-behalf-of` and every `ctx.tokenFor` failed with `HTTP_TOKEN_EXCHANGE`. It now carries `typ: ID`; other providers ignore it. The *Security defaults* Keycloak steps are corrected as well: `admin-fine-grained-authz:v1` (a plain `admin-fine-grained-authz` answers 501 on 26), the realm's *Require SSL* over plain HTTP, enabling permissions before creating the policy, and the `User already exists` refusal for users who already exist in the realm, with its two remedies. Found by the pre-2.53 chaos campaign against a Keycloak 26.4 container.
- **A collapsed step group draws its members' compensations.** Folding a group into one card hid the rollback lines of its members, so their compensation steps floated unconnected beside it. Those lines now leave from the card, and the layout places the compensations next to it. The IDE plugins get this with the bundle.
- **The console on Mateu 3.0.27.** Mateu goes from 3.0.13 to 3.0.27 across the engine, the examples, the testbench and the demos.
  - A web component's `attributes` survive a save from the console's forms editor: the framework now rebuilds a map inside a row of the form's fields. The EventConductor-side workaround (`Forms.keepComponentAttributes`) is gone.
  - The fields grid shows those attributes as `value: 4, max: 5` instead of `[object Object]`.
  - 3.0.26 also fixes a 3.0.25 regression that broke the console's home page ("Dialect must not be null" from a JSON-schema validator's internals).
  - 3.0.27 sends browser security headers by default (a baseline `Content-Security-Policy`, `X-Content-Type-Options`, `Referrer-Policy`, `Permissions-Policy`, `Cross-Origin-Opener-Policy`) on the Mateu endpoints, next to the console's own.
- **Console *New* respects namespace isolation.** With `workflow.security.namespaces.enabled=true`, starting a process from the console's *Processes › New* for a definition in a namespace the caller is not granted **created the process** (and then refused to show it): the check the REST and MCP doors make was not made by the console. It is now refused before anything is created, with the missing `namespace:<name>` grant.
- **The console says "Not allowed" when starting a process or a batch operation is refused.** Starting a process from *New* for a definition the caller may not start (its `requiredRoles`/`requiredScopes`, another namespace), "Retry/Cancel all matching" and *Batch operations › New* showed "Something went wrong" with a reference id. They now show the refusal, naming the missing grant, like the process and workflow views (2.52); a batch filter the service rejects is shown as written. Completing a task whose answers the form refuses shows why instead of an error.
- **Process index on MariaDB:** the listing's text filter used `||`, which MariaDB reads as OR (it matched nothing), and its page used `NULLS LAST`, which MariaDB does not accept.
- **A step group undoes its steps newest first even when two finished at the same instant.** The group's recovery ordered its compensations by when each step finished, with no tie-break, so two steps that finished at the same instant (the workflow-test kit's frozen clock, or a coarse clock) were undone in definition order — the earlier step first. They are now tie-broken by definition order, the later step first, as a whole-process rollback already did.
- **A form imported from a directory without an `id` kept its `requiredScopes` and `requiredRoles`.** The path-derived id was given through the old four-argument constructor, which dropped both, so the form's tasks were open to anyone.
- **Oracle:** the DBMS_LOCK dialect called `RELEASE` as a procedure (it is a function: every unlock failed) and allocated its handle with `ALLOCATE_UNIQUE`, which commits the caller's transaction (now `ALLOCATE_UNIQUE_AUTONOMOUS`); the lock service's waiter query used `LIMIT 1` (now one fetched row) and its bounded wait relied on the driver's out-of-band cancel, which a proxy or port forward can drop (now `FOR UPDATE WAIT n`); the outbox and HTTP-task claims applied their limit in a `ROWNUM` subquery, before `SKIP LOCKED`, so two nodes picked the same rows and one came back empty (now bounded by the fetch); the process index's text filter failed on CLOB columns.
- **A definition with a description longer than 255 characters loads.** `workflow_definition_entity.description` was `VARCHAR(255)` from the first schema, and the mapping declared no length, so on a database that enforces lengths (PostgreSQL, MariaDB, Oracle) such a definition failed to import, quietly. It is `TEXT` now (workflow V66, on every database), and so are two other free-text columns that were capped the same way: a process's `rollback_reason`, which quotes a step id, and a form field's `label` (forms V13). A regression test loads a definition with a 2,000-character description on H2, MariaDB and Oracle.
- **A rollback on a connection the pool had already evicted parked the event.** After a fatal error HikariCP replaces the connection with a stand-in whose rollback throws `SQLException("Connection is closed")` with no SQLState, which the engine did not recognise as a connection failure; during a database outage the outbox and upstream consumers parked such events on the dead-letter topic. It is now retried. Found by the pre-2.53 chaos campaign.
- **A deadlock inside a failed JDBC batch parked the event.** When the database rolled a transaction back as a deadlock victim and the batch went on to a duplicate-key error, only the duplicate was seen and the event was dead-lettered (a CONTINUE_AS_NEW process then stayed RUNNING forever). The engine now walks each `SQLException`'s chain and retries a transaction the database rolled back itself (SQLState `40001`/`40P01`, MySQL/MariaDB `1213`/`1205`, Oracle `ORA-00060`); a plain duplicate is still parked. Found by the pre-2.53 chaos campaign.
- **Replicas starting together on an empty database all come up.** Two engines starting at once raced on the schema history table, and the loser failed to boot (*Unable to baseline schema history table … as it already exists, and is empty*). That refusal now means "another replica is migrating": the engine waits and retries, backing off up to 90 s. Found by the pre-2.53 chaos campaign.
- **Standalone orchestrator: HTTP workers with a worker key get through.** Its Spring Security chain answered 401 to a worker that sent only its `workflow.workers.http.api-keys` key, before the engine could check it. A worker-API request with a valid worker key is now let through (the key opens nothing else); one without a key or with a wrong one is still authenticated by the chain. Found by the pre-2.53 chaos campaign.
- **Standalone orchestrator: the engine's JWKS is public.** With `eventconductor.security.enabled=true`, `/workflow/.well-known/jwks.json` needed HTTP Basic, so remote workers could not verify task assertions (`TASK_ASSERTION_INVALID unreadable assertion`) and an identity provider could not verify the engine's subject tokens. It is now `permitAll`; nothing else is opened. Found by the pre-2.53 chaos campaign.
- **Standalone orchestrator: the built-in workers get on-behalf-of tokens.** In kafka mode `HTTP_CALL` with `auth: { type: on-behalf-of }` failed with `HTTP_CONFIG: No token exchange is configured for this worker`, because the built-in workers looked only at `eventconductor.worker.token-exchange.*`. When that is unset, they now exchange through the engine beside them (`workflow.security.token-exchange.*`). Found by the pre-2.53 chaos campaign.
- **A stopping HTTP worker's activations leave the waiting queue at once,** so the waiting count and the waiting-activations gauge no longer count activations that have already answered.
- **A USER_TASK's `escalateTo` route is an on-timeout route.** The validator warned that such a task "has 2 outgoing flows but is not a FORK", and the graph drew the escalation target as an ordinary line with a "false" chip. Both now treat it as the on-timeout target it is.
- **Graph: timeout and retries only where they apply.** The properties panel showed *Timeout* and *Retries* on every step type; they are now shown on the types that can time out or be retried (ACTION, DYNAMIC, USER_TASK, RULE, WAIT_FOR_MESSAGE, PROCESS, HTTP_CALL, LLM_CALL, PUBLISH_EVENT, AGENT), and on any other step only when its YAML sets them, with a note that the type ignores them.
- **Graph: a wider properties panel, resizable by its left edge** (360 px by default, 260–720 px, remembered; double-click the edge to reset), and mapping rows wrap instead of cutting names and values off.
- **Graph: a guard chip stays off the name under a CHOICE, an event or a gateway.**
- **IDE plugins: a `TaskRegistration` built by a helper inside a `@Bean` is found,** so the ACTION panel no longer says *Implementation: None found* for it (VS Code and IntelliJ).
- **Console: the Workflow definitions and Processes lists sort by the column header clicked.** Both turned the arrow and left the rows where they were.
- **Console: a resolved incident's page says it is resolved** (with a link back to the Incidents list) instead of failing with "Something went wrong".
- **Console: the process Operations tab shows each operation's reason in a column of its own,** so a long audit line no longer hides it.
- **A refused start still cancelled the running process under `businessKeyPolicy: terminateRunning`.** The holder was cancelled before the start was judged; it is now cancelled only once the start is known to go ahead.
- **In Kafka mode the forms engine could lose task events or apply them out of order.** Its listener handed each event to a new thread: a failure was logged and the record acknowledged, and a task's request, cancellation and escalations raced. They are now handled on the consumer thread, in order, and a failure is redelivered and dead-lettered like any other.
- **An escalation arriving while a task was being completed could reopen it, and a release or reassignment could overwrite a completion.** The use cases read a task, decided and saved the whole row. Each transition now applies to the task as stored (row lock in JPA, compare-and-replace in MongoDB, atomic in memory) and re-checks its status. No schema change.
- **The memory and MongoDB form stores accepted forms the schema refuses.** `FormValidator` only ran in the JPA store; every store validates on save now, so an import reports an invalid file whatever the persistence.
- **MCP refused a bearer token the engine had verified.** With `workflow.security.jwt.*` and no Spring Security it answered 403, and `/mateu/mcp` did not verify tokens at all. A verified token now opens the MCP endpoints, as it already did the REST API.
- **`['ES','PT'].contains(country)` and `(1..5).size()` evaluated to null.** The sandbox's permissions hid JEXL's own collection functions; they now answer.
- **A task whose result the engine would never accept was executed again and again, for ever.** An output over the engine's input limits (a value over 1 MiB, too many variables) was answered `503`; the worker gave up, the lease expired, and the handler ran again at every expiry, side effects included. The engine now fails the step itself with a non-retryable `WORKER_REPLY_REJECTED` and answers `422 REJECTED` (HTTP, SSE, gRPC; a refused reply over Kafka fails the step too), and the remote worker and the Python SDK report a task as failed when its completion is refused as invalid.
- **A handler that threw a `java.lang.Error` (`NoClassDefFoundError`, `StackOverflowError`, `AssertionError`…) was never reported.** `TaskDispatcher` caught `Exception` only, so the task came back at every lease expiry. It now fails the step like any other handler failure.
- **The Python worker SDK never reported a task whose output it could not send.** A non-mapping or non-JSON output raised in the reply path. It is now an `INVALID_OUTPUT` failure, and failure messages are cut to fit.
- **A task no worker ever answers is no longer delivered without end.** New `workflow.workers.http.max-deliveries` (default `100`, `0` disables): past it the step fails with `TASK_DELIVERY_LIMIT`.
- **A remote worker over gRPC could not receive a task over 4 MiB.** The client's inbound limit is now `eventconductor.worker.remote.grpc.max-message-size` (default `16MB`).
- **A rate-limited task could be lost for good.** Its waiting row was claimed in one transaction and the task dispatched in another, so a pod dying in between, or a dispatch throwing an `Error`, left the step `PENDING` for ever. The claim is now part of the dispatch's transaction and any failure puts the task back.
- **Rate-limit fairness only held within the oldest rows of a topic.** A process with a long backlog still starved the others beyond that window. The turn order now covers the whole queue.
- **The HTTP worker queue deleted tasks that were still owed.** `orphan-retention` (7 days) purged by age alone, including tasks nobody had served yet and tasks a worker held and kept alive. A task is now purged for its age only if its step has finished or is gone.
- **A late cancellation dropped the retry.** The HTTP queue cancelled by task id; a cancellation of a timed-out attempt arriving after the retry was queued removed the retry. It now cancels the attempt it names, or an earlier one.
- **Valid task contracts could generate Java that did not compile**: attributes called `notify`, `wait` or `_`; descriptions containing `*/` or a backslash followed by `u`; an error code called `String`. Names that map to one Java name (`confirm-booking`/`confirm_booking`, `first-name`/`firstName`, `SOLD_OUT`/`SoldOut`) now fail the generation with a message naming both.
- **An HTTP_CALL header that cannot be sent spent the step's retries.** A line break in a header value, an illegal or reserved header name, or an invalid method is now a non-retryable `HTTP_REQUEST` failure.
- **Memory and Mongo mode, and the workflow-test kit, ran definitions the engine refuses on JPA.** Only the JPA repository validated a definition on save and stamped its steps with the definition's id. With `workflow.persistence=memory` (the default) or `mongo`, a precondition cycle, a duplicated step id, two `START`s or `forEach` with `repeat` imported and ran, so a green kit test said nothing about whether the definition would import in production; and a definition deployed with `runtime.deploy(...)` dispatched tasks naming no workflow and no topic, so `whenTask(<topic>)` never matched. Every store now applies `WorkflowDefinitionValidator.validate` and stores stamped steps, on save and as the classpath loads (a file that fails is logged and skipped; its source is validated for unknown keys too).
- **Mongo mode: a disabled or archived definition came back active after a restart.** The runtime status is left out of a definition's JSON, which is all the document held; it is now kept beside it.
- **A misspelled `onTimeoutStepId` turned a timeout into a completed process.** The id was never checked: a missing step, the step itself, the `START` or a step the timed-out one waits for all validated, the timeout counted as handled, nothing ran and the process ended `COMPLETED` with what followed cancelled. The engine and `eventconductor:validate` now refuse them (shared `RouteRules`), together with a `USER_TASK` `escalateTo` naming the `START` or an upstream step and a `compensationStepId` naming a `START`, `END` or `CONTINUE_AS_NEW`. A step named as an on-timeout branch no longer needs a precondition of its own.
- **A link with `onFalse: DISCARD` on a step with a `preconditionExpression` hung the process.** Each guard alone skipped the step; folded together they were read as a wait and the step stayed `CREATED` for ever. The folded link keeps the link's own `onFalse`.
- **Two files declaring the same id imported one over the other.** The winner depended on the file system's order, and on JPA every import recorded two more versions. Imports read files in path order and an id declared twice is an error naming both files; neither is imported. Workflows, forms and rules.
- **A workflow file with a misspelled `name` archived its definition.** The file was skipped without a word and the prune then treated the definition as removed. A `.ec` / `.ec.yaml` / `.workflow.yaml` file (or one whose steps are workflow steps) without `name` or `steps` is now an import error, which stops the prune.
- **`limitConcurrentExecutions` / `maxConcurrentExecutions` / `enqueueOnLimit` were documented and shown but never enforced.** They still are not; the docs, the schema and the console now say so and importing a definition that sets them logs a warning. Use `startPolicy` to limit starts.
- Docs: an `END` with several incoming links takes the first one (as an `XOR` join), which `step-types.md` did not say.
- **A long synchronous flow in embedded mode with in-memory persistence died with a `StackOverflowError` after about a hundred steps.** Each step completed inside the previous one's dispatch, so the stack grew with the flow; a forEach over a few hundred items or a long `repeat` was enough. Inline dispatch now runs through a per-thread queue, so the stack depth is that of one step, and any `Throwable` from a worker ends its step in ERROR and no longer leaves it non-terminal.
- **`_` and `%` in a listing or batch filter matched as wildcards, so a batch filtered by `_` selected every process.** The text was placed in a `LIKE` pattern unescaped. It is now escaped, with an explicit `ESCAPE` clause, in the engine's listings and in the process index on every vendor.
- **Requests that started a process with the same business key at the same time answered 500 to all but one.** Each found the key free and the database's unique key rejected the rest. They are now answered like a retry: 200 with the process that took the key, 409 if it belongs to another definition.
- **A cron occurrence could start (or cancel and restart) a process once per replica when the definition's `businessKeyPolicy` was not `unique`.** The policy handed the occurrence's key to the second replica's start. The key of a scheduled start is never handed over.
- **A legacy `cronExpression` lost its starts in the hour repeated when clocks go back.** The key was the local time, the same for both passes. The second pass now carries its offset; all other keys are unchanged.
- **A null among the variables to remove, a null value in a migration's variable mapping, a blank variable name or a NUL character answered 500, or were accepted and failed later.** They are refused as a 400. NUL is refused on every store, not only where PostgreSQL would reject it.
- **A worker report in an unexpected status was applied as it came.** `CREATED` re-dispatched the step, `CANCELLED` ended it with nothing after, and `COMPLETED` for a step not yet dispatched completed it. A report is taken only as RUNNING, COMPLETED, ERROR or TIMEOUT (review or cancellation only from an agent invocation) and only for a dispatched step; anything else is ignored with a warning.
- **A saga that was rolling back, or had rolled back, could be retried into COMPLETED with its work undone.** Nothing told a failed process that is undoing its work from one that is simply failed, and a cancel relabelled COMPENSATED as CANCELLED, which a retry accepts. Retry, restart and step retry are now refused (409; skipped by batches and incident retries) during and after a rollback; cancel no longer overwrites COMPENSATED or COMPENSATION_FAILED, and cancelling a rollback leaves the process COMPENSATION_FAILED.
- **Retrying a step whose failure its group had already handled reached both ends of the flow.** The step retry is refused once the group's `onError`/`onTimeout` route has been taken.
- **A step run several times by a loop had every compensation undo the last pass.** Compensations read the process variables; a compensable step's output is now kept on its run and each compensation sees what its own pass reported.
- **Two steps sharing one compensation step: only the newest was undone, and the process still ended COMPENSATED.** The compensation now runs once per step it undoes.
- **An XOR join with `compensateLosers` inside a loop undid the winner of an earlier pass.** Each pass's losers are now its own.
- **A PROCESS step with retries started its next child while the failed one was still compensating, and a new run could take a business key from a run still rolling back.** A rolling-back process has not ended: the parent step is told when the rollback ends, and `businessKeyPolicy` and the singleton start policy wait for it.
- **A child that completed while its PROCESS step waited to retry was thrown away, a second child started and the step timed out.** The completion now completes the step.
- **A child its PROCESS step had replaced could still complete the step, leaving the current child orphaned.** Only the latest child answers, and a replaced child cannot be retried or restarted.
- **Cancelling a parent just after its PROCESS step started could leave the child running.** The child is created under the parent's lock, and only while the step still waits.
- **A PROCESS step whose child definition is disabled, archived or missing waited for ever.** The step now fails, without retries, naming the definition.
- **Resuming a paused process fired its step group's timeout, and ran a delayed loop pass, at once.** Both clocks are shifted by the pause.
- **A retry of a run whose business key a later run had taken gave two live runs of one key.** It is refused.
- **A late step injection added, and ran, steps in a process that had ended.** An injection is accepted only from a DYNAMIC step still at its worker.
- **Text that starts with a JSON value was cut down to that value.** A process variable is read as structure when it holds a JSON object or array, and every place that did so stopped reading at the end of the first value. `[4711] Login fails on Safari` reached a step with an `input` mapping as `[4711]`, `[ ] buy milk` as `[]`, and `{"a":1} <- sample` as `{"a":1}`. The same happened in a `forEach`'s scope and `output`, in templates and the function library, in an inbound event's payload (`2024-01-15` was the number 2024), in a human task's candidate lists and in a Java worker's typed input (`12 monkeys` bound to an `int` as 12). A value is now JSON only when all of its text is one JSON value; anything else is the text it is. A `forEach` whose `items` string has text after the array now fails instead of iterating over the part that parsed.
- **A RULE step treated anything Java can parse as a number.** Seats `12F` and `12D` were both 12.0, so a decision table answered `12D` with the row for `12F`. The cell `0123` did not match the variable `0123`. A rule that copied a variable to an output wrote back `1.2345678901234567E19` for a twenty-digit account number, `100000.0` for `1E5`, `3.0` for `3F` and `1.1` for `1.10`. A fact and a cell are now numbers only when written as a plain decimal literal (`100`, `-3`, `99.5`), held exactly (`BigDecimal` when there is a fraction). A text equals a number only when it is that number. A variable a rule passes on comes back unchanged, and a map or list output is written as JSON. Outputs computed from a fractional variable are exact decimals and may print with more digits than before.
- **`'12D' == 12` was true in a guard.** JEXL read a string operand with Java's literal syntax, so the float suffixes (`12D`, `12F`), hexadecimal floats, `NaN` and `Infinity` compared as numbers. Only decimal notation does now.
- **A rule removed by a git or directory import kept being evaluated by remote runtimes.** Pruning deleted the rule from the catalog without publishing `RuleDeleted`, so a runtime with `rules.kafka-refresh` used it until restart. The event is now published for every pruned rule.
- **A rule catalog that could not be reached emptied the rule cache.** A reload cleared the cache before asking the catalog, so every RULE step failed while the catalog was down, and a concurrent evaluation could see a partly loaded catalog. The cache is now replaced in one step once the catalog has answered. The rules already cached keep answering meanwhile, and the reload is retried after 10 seconds (or the TTL, if shorter).
- **An inbound event carrying a huge variable was written whole to the log.** The upstream door logs each event before judging its size, so a megabyte reply was a megabyte line, once per delivery. The line is now cut to 4,000 characters and says how long the event was.

## [2.52.0] - 2026-12-17

### Added

- **Namespaces: group workflows, processes and tasks by team or tenant, and isolate them.** A definition declares `namespace: billing`; its processes belong to it (read through the definition, so moving a definition moves them) and its human tasks carry it. Every listing filters by it, with `-` for none: REST `GET /workflow/api/processes?namespace=` and `GET /forms/api/tasks?namespace=`, the MCP `listProcesses`/`searchTasks` `namespace` parameter (and `listWorkflowDefinitions` shows it), a *Namespace* filter on the console's Processes and Tasks pages, and a column on Workflows. With `workflow.security.namespaces.enabled=true` a caller sees only the global definitions and the namespaces a role or scope `namespace:<name>` grants it (`namespace:*` for all), with their processes and tasks: the rest is missing from every listing, and reading or operating on it is refused (403). This applies to task admins too, and on top of `requiredScopes`/`requiredRoles`. The forms engine reads the same property. Stored as `workflow_definition_entity.namespace` (Flyway `V65`) and `form_execution_entity.namespace` (forms `V10`); part of the version. See *Namespaces*.
- **Step groups: handle a failure in one part of the flow.** Declare `groups: [{id, name, timeout, onError, onTimeout}]` and put steps in one with `group: <id>`. When a step of the group fails for good (ERROR after its retries, or a TIMEOUT it does not route itself), or the group's own `timeout` elapses since its first step started, the engine cancels what of the group is still running or waiting. It then compensates the group's completed compensable steps, newest first, and routes the flow to `onError`, or `onTimeout` for the group's own timeout. The failure is handled there: the process neither fails nor rolls back as a whole. A group's timeout does not spend the step's retries and overrides its own `onTimeoutStepId`. A group without a route for what happened fails the process as before. Validated by the engine and the Maven plugin (shared `GroupRules`): routes outside the group; no START/END/compensations/fallbacks as members; no `loopBack` over a member; top-level steps only. Stored as `workflow_definition_entity.groups_json` (Flyway `V64`); part of the version. See *Retries, Timeouts & Compensation › Step groups*.
- **A fallback for a compensation that fails: `onErrorStepId`.** A compensation step can name a step (with no preconditions) to run when it fails for good. Once that step completes, the rollback goes on with the next compensation and the process ends `COMPENSATED` instead of `COMPENSATION_FAILED`. If the fallback fails too, the rollback stops as before. It applies to whole-process rollbacks, compensating `END`s and group recovery.
- **The graph draws step groups.** An open group is a dashed frame round its steps, laid out as one block, with its name, routes and timeout. Its toggle, or a double click, collapses it into a single card: what entered or left the group now enters or leaves the card, and the card's route edge leads to `onError`. In a process view the card takes the group's state: failed, running or completed. A compensation's `onErrorStepId` fallback is drawn as a rollback line. The IDE plugins get this with the bundle.
- **Forms: `output` fields, and fields that start from the process's values.** A field with `output: true` shows the process variable of the same id, read-only, and is never submitted: a value posted under its id is dropped, so the form cannot overwrite the variable it shows. It cannot be `required`. An input field whose id matches a process variable now starts from that value, and an answer already saved on the task still wins. The visual form editor has an *Output* checkbox. Stored as `field_entity.output_only` (Flyway `V9__field_output`). See *Form Definitions › What the form shows*.

### Changed

- **Process view: a step cancelled before it ever started is dimmed** with the rest of what did not run. Before, it was drawn at full opacity like a step that ran.

### Fixed

- **The form editor keeps who may work on a form.** Saving a form from the admin console's editor dropped its `requiredScopes` and `requiredRoles`, which made its tasks open to anyone. They are now kept, and the editor shows them as two fields (comma-separated) under the description. An editor that does not send them leaves the stored values as they are.
- **IntelliJ plugin: *New Worker* works again.** Creating a worker failed with a Velocity error (`ResourceManagerImpl does not implement ResourceManager`) because the IDE's own Velocity, on the thread's context classloader, was picked up instead of the plugin's. The plugin now renders the archetype with its own classloader, and a failure is logged to the IDE log with the dialog pointing there.

## [2.51.0] - 2026-12-16

### Added

- **A worker archetype: a new remote worker service on Spring Boot, plain Java, Micronaut or Quarkus.** `mvn archetype:generate -DarchetypeGroupId=io.mateu.workflow -DarchetypeArtifactId=worker-archetype -Dframework=spring-boot|java|micronaut|quarkus -Dtopic=…` (and optionally `-DstepId`, `-DstepVersion`, `-Dhandler` for the example task) generates a project ready to run. It includes an example `TaskHandler`, its `TaskRegistration`, the framework's wiring, `application.properties` that reads the engine URL and the worker key from `EVENTCONDUCTOR_URL` / `EVENTCONDUCTOR_WORKER_KEY`, a test and a README. See *A New Worker Service*.
- **`RemoteWorkers`: a remote worker without Spring.** `RemoteWorkers.builder().config(map).registrations(list).build()` builds the same `RemoteWorker` that `WorkerRemoteAutoConfiguration` builds in Spring Boot. It takes `eventconductor.worker.remote.*` keys from any source (kebab, camel or environment case; durations as `20s`, `PT1M` or milliseconds), plus `strict`, `tracing`, `encryption` and a custom `transport`. The autoconfiguration now delegates to it.

### Changed

- **`worker-remote` no longer brings Spring.** `spring-boot-autoconfigure` and `spring-context` are now optional dependencies of `worker-remote`. `spring-aspects`, which the root pom gives every module, is now optional in `worker-remote`, `worker-api`, `shared`, `definition-analysis` and `worker-grpc-api`. A Spring Boot worker already has Spring and is unaffected. A worker without Spring gets only `worker-api`, `shared`, Jackson and SLF4J.

### Fixed

- **Admin console: the actions in a process's toolbar no longer show an error.** Cancel, pause, resume, retry and
  restart ran, but the page then failed to redraw (an NPE in Mateu's `ReflectionFormFieldMapper`, on the diagram
  field). They now answer the process loaded again, so the page is drawn as when it was opened.
- **Admin console: creating a process with a business key in use says so.** No process was created and the page
  showed "not found" without a word. Now the form reopens with *There is already a process with business key '…'
  (id, status)*.

- **A task no longer waits for the lease of a worker that has stopped.** When a long-polling worker stopped, the
  engine kept holding its `/activate` request until `waitMs` ran out (20 s by default): a servlet container does
  not notice that the caller hung up. A task queued in that time was leased to the dead request. Nobody read it,
  so the task waited for its lease (60 s by default) before another worker, already waiting, got it. Now:
  - the engine has `POST /workflow/api/workers/deactivate` `{workerId}`, which ends that worker's waiting
    activations at once, empty;
  - it also has `POST /workflow/api/workers/tasks/{id}/release` `{leaseToken}`, which gives a task back: the next
    worker gets it now;
  - `worker-remote` calls `deactivate` when it stops with a long-poll open. It runs a task leased in the same
    instant, and gives back one it will not run (one that arrived after its executor stopped, or more than it
    asked for) instead of leaving it to its lease;
  - the Python SDK calls `deactivate` in `stop()`, which then returns at once instead of after the long-poll's
    wait. It gives back a task that arrives after shutdown.

  A worker against an engine before 2.51 logs the refused call at debug level and behaves as before. SSE and
  gRPC workers were not affected: the engine notices a broken stream and gives back what it could not push.

## [2.50.1] - 2026-12-14

### Fixed

- **gRPC workers no longer drop every task when the worker's clock is ahead of the engine's.** `worker-remote` with `delivery=grpc` dropped a buffered task once the engine's `deadline` had passed by the worker's own wall clock. With a worker clock a few minutes ahead, every pushed task was dropped on arrival as *"waited for a free slot past its lease"* and redelivered until it ran out. A buffered task now expires on the worker's monotonic clock, counted from its arrival for the lease the worker asked for. The engine's `deadline` stays informational.
- **SSE workers send what a task reports while it runs.** With `delivery=sse`, `TaskContext.log/warn/error`, `resource` and `variables` were dropped (*"does not carry log lines"*): the SSE transport did not pass them on to the HTTP endpoints it uses for replies. It does now, as long-polling does.

### Upgrading

- **Spring Boot 4.1 applications with `worker-grpc-server` or `worker-grpc-api`** must manage `com.google.protobuf:protobuf-java` at 4.35.1 or later. Spring Boot 4.1 manages 4.34.2, and the generated stubs refuse to load on it (`ProtobufRuntimeVersionException: gencode 4.35.1, runtime 4.34.2`), so the gRPC server fails at startup. Spring Boot 4.2 manages 4.36.2, which is fine.

## [2.50.0] - 2026-12-14

### Added

- **Workers over gRPC: one bidirectional stream per worker.** The engine pushes tasks and the worker sends completions, failures, heartbeats, log lines, resources and variable updates back on the same stream (`worker.proto`, service `eventconductor.workers.v1.WorkerStream`, rpc `Connect`, in the new artifact `worker-grpc-api`). **Engine:** add `worker-grpc-server` and set `workflow.workers.grpc.enabled=true`, beside `workflow.workers.http.enabled=true`: it serves the HTTP worker queue, with the same topics, leases, limits and `api-keys` (sent as `x-api-key` metadata; the engine's `workflow.message-api.api-key` works too, Spring Security does not open the gRPC port). Also `port` (`9095`), `max-streams` (`100`, then `RESOURCE_EXHAUSTED`), optional TLS (`tls.enabled`, `tls.cert-chain`, `tls.private-key`; off by default), `max-inbound-message-size` and `permit-keep-alive-time`. After the worker's `Hello{worker_id, topics, max_tasks, lease_ms}` the engine leases tasks for the stream through the long-poll's own dispatcher, so claims, leases, lease tokens, attempts, redelivery and the *RUNNING on worker …* report are an `/activate`'s. It never holds more than `max_tasks` leased and unanswered: a slot frees on a completion or failure, on a reply refused as gone, or when a lease runs out without a heartbeat. Each message carries a `request_id`, echoed in `Ack`, `Error` (codes as the HTTP API's reasons) or `Cancelled`. A stream that ends reports nothing, and its tasks are redelivered when their leases expire. The engine's shutdown ends every stream with `UNAVAILABLE`. **Java worker:** `worker-remote` with `eventconductor.worker.remote.delivery=grpc` (default `polling`), `grpc.target=host:port` and `grpc.tls`, plus `worker-grpc-api` on the classpath (optional, so a polling worker carries no gRPC). It uses the same `RemoteWorker` (concurrency, heartbeats, reply retries, cancellation, graceful shutdown) and reopens a broken stream with the same back-off. `url` is not needed. `transport=grpc` now means `delivery=grpc` instead of failing at startup. See *Workers over HTTP → gRPC workers*.
- **Task handlers report logs, resources and variables while they run — in every worker transport.** `TaskContext` gains `log(String)` / `warn(String)` / `error(String)` / `log(MessageType, String)` (lines in the step's log, beside the engine's own: *Messages* tab, or *Errors* for Error, and `GET /processes/{id}/logs`), `resource(name, url)` (a named link in the process's *Resources* tab) and `variables(Map)` / `variable(name, value)` (merged into the process at once, visible while the step still runs); `progress(String)` now also logs its message as an Info line. Embedded, Kafka and remote workers carry them (`TaskReplySink.logged` / `resourceCreated` / `variablesUpdated`, default no-ops; `RemoteTaskTransport.log` / `resource` / `variables`). They are best effort — a report the engine does not take is logged by the worker and dropped, never failing or redelivering the task — and bounded per attempt (500 log lines cut to 8 192 characters, 50 resources, 200 variable updates; `eventconductor.task-report.*` system properties). A resource must be an absolute `http`/`https` URL. Variables are bound and sealed like the task's output, travel as a `RUNNING` status report carrying them, and are not applied for a step with an `output` mapping (the engine logs a warning instead: only the mapping reaches the process). `MessageType` gains `Warning` (shown with the non-error lines). See *Implementing Workers → Reporting intermediate progress*.
- **HTTP worker API: `POST /workflow/api/workers/tasks/{id}/log` `{attempt, level, message}`, `/resources` `{attempt, name, url}` and `/variables` `{attempt, variables}`**, checked like `complete` (`404`, `409 STALE_ATTEMPT` / `CANCELLED`, `503`), the task staying the worker's. `HttpTaskService` exposes `log`, `resource` and `variables` for the coming push transports. See *HTTP worker API → Reporting while the task runs*.
- **Resources reach the process.** `TaskResourceCreated` was accepted and never handled; the engine now keeps it (both persistences, idempotent by resource id, at most 50 per step execution) and serves a process's resources at `GET /workflow/api/processes/{id}/resources`.
- **Workers over HTTP: task streams over SSE.** A worker can now be pushed its tasks on a Server-Sent Events stream instead of long-polling: `GET /workflow/api/workers/stream?workerId=…&topics=a,b&maxTasks=4&leaseMs=60000` (`text/event-stream`, the worker API's credentials). Each leased task arrives as `event: task` with exactly the JSON of one `/activate` task — same claim, lease, `attempt`, `leaseToken`, `delivery` and `RUNNING` report, through the same dispatcher (a waiting stream takes one of the node's `max-waiting` slots, like a long-poll). The stream never holds more than `maxTasks` tasks leased and unanswered: an answer on the same node frees the slot at once, one on another node or an expired lease within `workflow.workers.http.sse.verify-interval` (1 s). `event: ping` every `sse.keepalive` (15 s) keeps proxies from cutting it; a worker that goes away stops being leased to, and what it was already pushed keeps its lease (answered, or redelivered when it expires — at least once). The engine rotates a stream after `sse.max-duration` (30 min) so connections rebalance; at most `sse.max-streams` (100) per node, then `429`. On by default with `workflow.workers.http.enabled=true`; `workflow.workers.http.sse.enabled=false` turns it off. Replies, heartbeats and failures are the existing POSTs. See *Workers over HTTP → Task streams (SSE)*.
- **`worker-remote`: `eventconductor.worker.remote.delivery=sse`.** The remote worker receives over the task stream instead of long-polling (default `polling`, unchanged): it opens the stream with `maxTasks` = its free slots (reopening it when it has room for more), sends `api-key` and every `headers.*` as the HTTP transport does, runs pushed tasks through the same dispatcher, heartbeats and replies over HTTP, reconnects with its usual back-off when the stream breaks or goes silent for three keepalives, and at once when the engine rotates it. JDK `HttpClient` and a small SSE parser, no new dependency. `transport=sse` is accepted as an alias. Needs an engine 2.50+.

### Upgrading

- Upgrade the engine before workers that use the new reporting: an engine older than 2.50 cannot read a `Warning` log line and keeps no resources.

## [2.49.0] - 2026-12-13

### Added

- **Workers over HTTP: an activated task shows its step RUNNING, and on whom.** Until now a step served over HTTP stayed `PENDING` in the console and the API until its worker replied. Activating (leasing) a task now reports it `RUNNING` for the activation's `workerId` — the same status change a Kafka worker sends when it starts, with the dispatch's `attempt`, through the same path a reply takes, so an attempt the engine has replaced or a step that already ended drops it. The step execution's `workerId` (processes API, MCP tools, the graph's hover card) names the holder, and the process log says *Running on worker py-1*. A redelivery logs *Task redelivered to worker py-2 (delivery 2): …* and names the new holder. An expired lease leaves the step `RUNNING` with its last holder until the task is taken again: nothing watches leases expire, and `PENDING`/`RUNNING` are the same to timeouts (counted from the step's start), cancellation and the stalled-step report. Replies, `409 STALE_ATTEMPT`, first-reply-wins (`404`), cancellation through the heartbeat and the API's shapes are unchanged. `TaskStatusChanged` gains an optional `workerId` (omitted from the JSON when null). See *Workers over HTTP → Leases*.
- **Run a workflow locally, like a `main`.** A new module, `workflow-runner`, and a release asset, `eventconductor-runner-<version>.jar`: `java -jar eventconductor-runner-<v>.jar flow.ec.yaml` starts a process of its own, runs that one definition to its end and exits with a code a script can read (0 completed, 1 ended otherwise, 2 invalid, 3 waiting for input, 4 timed out). It is the test kit's engine in memory: `HTTP_CALL` and `LLM_CALL` go out for real (unless stubbed, or `--offline`), USER_TASKs, tasks whose worker is not in the run and awaited messages are asked at the console (`key=value`, JSON, `:fail CODE`, `:wait`, `:abort`), and timers, timeouts, backoffs and deadlines happen at once, the clock jumping to them. `--scenario` runs a test-kit scenario and goes on at the console; `--save-scenario` writes the run down as one, so a run tried by hand becomes a test. `--config eventconductor-dev.properties` reads the project's connections, as the IDE's local engine does. See *Running a Workflow Locally*.
- **Debug a workflow locally.** `--debug <port>` makes a local run a Debug Adapter Protocol server (the runner is the adapter; see `modules/workflow-runner/DEBUG-PROTOCOL.md`): breakpoints on steps — a line of the step in the YAML, or a step id from the graph editor — with conditions and hit counts, *Step failures* (stop before a retry or compensation), step over / into / out from step to step and across child processes, each process a thread, the process's variables (editable), the step, what it was sent and its output as scopes, expressions evaluated over the variables, and the console's questions answered from the debugger's REPL. The console is mirrored as `output` events, and an `eventconductor.step` event on every transition lets graph editors follow the run.
- **IntelliJ plugin: Run / Debug a workflow locally.** A run configuration type, *EventConductor Workflow*, runs one definition with the local runner in a process of its own — from the project view or editor menu (*Run / Debug '<name>'*), the ▶ on the definition's first line, or the graph's ▶ Run workflow (*Run locally / Debug locally (process)*). Start variables (JSON or a file), scenario, offline, timeout, runner arguments, VM options and `--config` (default `eventconductor-dev.properties`); the console takes the USER_TASK answers and explains the exit code; configurations save to `.run/`. Debug speaks the runner's DAP: line breakpoints on steps with conditions and hit counts, *Step failures*, processes as threads, steps as frames, editable variables, Evaluate, stepping, and the open graph lighting the current step. The runner jar is downloaded from the release like the dev engine's, or set in *Configure Local Runner*. In the graph editor, node breakpoints are the step's line breakpoints (a dot per node, F9), the stopped step is marked, and the toolbar's *Run locally* / *Debug locally* launch the run configuration.
- **VS Code: Run / Debug a workflow locally, like a `main`.** *EventConductor: Run Workflow Locally* and *Debug Workflow Locally* (text editor title bar, a CodeLens on the first line, editor and explorer menus, and **Run locally** / **Debug locally** in the graph's toolbar) start the workflow runner over the Debug Adapter Protocol, through a new `eventconductor` debugger type (`launch.json`: `program`, `variables` / `variablesFile`, `scenario`, `offline`, `timeout`, `config`, `args`, `vmArgs`, `java`). Breakpoints on steps — in the graph (a dot left of each node, or F9) as function breakpoints named with the step id, or on a step's YAML lines — conditions over the process variables, stepping through processes and child processes, editable variables, and the step a session is stopped at lit on the graph with the run's step statuses. The runner's console is the Debug Console, and an answer the run waits for (a USER_TASK…) is typed there. The runner jar is the release's `eventconductor-runner-<version>.jar`, downloaded once and checked against its SHA-256 (settings `eventconductor.localRunner.version`, `.jar`, `.java`).
- **Graph component: node breakpoints and a debug stop.** For IDE hosts, off unless set: `breakpoints` (step ids, drawn as a red dot in a gutter left of each node; a click or F9 fires `ec-breakpoint-toggle` `{stepId}`), `debugStoppedStepId` (an amber border and execution arrow, scrolled into view, apart from the monitoring overlay) and `host-local-run` (Run locally / Debug locally in the toolbar, firing `ec-run-local` `{debug}`). The console is unchanged.
- **IDE plugins: go to, or create, the code behind an ACTION step.** The graph component takes `implementations` (stepId → `{label, kind, ref, weak}`; `null`, the default, keeps it off) and fires `ec-open-implementation` `{stepId, ref}` / `ec-create-implementation` `{stepId, taskRef, stepJson}`: an ACTION node gets a `</>` badge (click or double-click: go to it; muted with nothing found: create), and its properties an **Implementation** field (Go to per entry, Create implementation…); hidden in read-only views. VS Code and IntelliJ find, across the whole workspace / project, a class implementing the generated `<Id>V<n>Task`, a `TaskHandler` given to `new TaskRegistration<>("<id>", …)` (a method reference to its method), and — weaker — the id in a `case` label or an `equals` (a hand-written worker); IntelliJ through the Java PSI when the Java plugin is there (optional dependency), both through a text reading of Java and Kotlin otherwise. *Create implementation…* writes a task contract (`.ectask`) plus a handler of its generated interface — recommended to share a task between embedded and remote workers — or a `TaskHandler` plus a separate `@Configuration` registration, with records from the step's `input`/`output` mappings, into the definition's module; the code depends on `worker-api` alone, so it moves to a `worker-kafka` service unchanged. In the YAML: a CodeLens (VS Code) or a gutter icon and Ctrl/Cmd+click (IntelliJ) on the ACTION's `id` line.
- **Graph editor: a palette in themed sections, with a search box.** The step types are grouped as Flow (START, END, REPLY, CONTINUE_AS_NEW), Work (ACTION, RULE, TRANSFORM), People & AI (USER_TASK, LLM_CALL, AGENT), Decisions & branches (CHOICE, FORK, JOIN), Waiting & time (TIMER, WAIT_FOR_MESSAGE), Integrations & messages (HTTP_CALL, SEND_MESSAGE, PUBLISH_EVENT), Composition (PROCESS, DYNAMIC) and Concurrency (LOCK, UNLOCK), followed by the Relations; each section folds under its header, remembered in the browser's storage. The search box filters as you type by label, type id and a few related words in English and Spanish, ignoring case and accents (`delay`, `approve`, `api`, `parallel`, `esperar`, `decidir`, `aprobación`…), hiding sections without a match and saying "No matches" when nothing does; Esc clears it, Enter picks the first match when it is a relation, and `/` in the graph focuses it. Dragging steps, the relations' link mode and the read-only view are unchanged.
- **Test kit: an API for programs that drive the runtime themselves.** `WorkflowTestRuntime` gains `begin()`, `liveCalls(boolean)` (an unstubbed `HTTP_CALL` / `LLM_CALL` / `AGENT` reaches its real handler instead of failing), `waitingTasks()` (USER_TASKs and unanswered tasks, as `WaitingTask`), `nextDueMoment()`, `processById(id)`, and `startScenario` / `checkExpectations` to run a scenario in two goes. Tests are unchanged.
- **Remote workers in Java: `worker-remote`.** The same `TaskHandler`/`TaskRegistration` code that runs embedded (`worker-embedded`) or over Kafka (`worker-kafka`) now runs in a separate Spring Boot application that serves it to an engine over HTTP — add the `io.mateu.workflow:worker-remote` artifact and set `eventconductor.worker.remote.url` and `.api-key`. It long-polls the engine's existing worker API (`/workflow/api/workers`, no engine change), asks for as many tasks as it has free slots (`concurrency`), heartbeats running tasks (`lease`, `heartbeat-interval`), honours cancellations (`TaskContext.isCancelled()`), retries replies while the engine answers `503`, backs off with jitter while the engine is unreachable (also at startup), and on shutdown lets running tasks finish for `shutdown-grace` and never acknowledges one it did not finish (an interrupted task sends nothing, not even a failure, and is redelivered when its lease expires). Delivery guarantees — the engine queue as source of truth, at least once, first reply wins, credit-based flow control — are spelled out in the guide and required of every future transport. A handler exception fails the task retryably (the step's `retries`), a `TaskFailure` with its code, a non-retryable one at once — the shared `TaskDispatcher` does the mapping, as in the other transports. Extra headers (`headers.*`) and the key's header name (`api-key-header`) are configurable for gateways in front of the engine; topics default to those of the registrations. The transport is a small SPI (`RemoteTaskTransport`) chosen by `eventconductor.worker.remote.transport` (`http`); SSE, WebSocket and gRPC are designed in `WORKER-TRANSPORTS-PLAN.md` and fail fast at startup for now. Guide: *Implementing Workers → Choosing a transport / Remote worker*; example: `examples/remote-worker` (one tasks module, run embedded and remote).
- **A Claude Code plugin.** The repository is a plugin marketplace: `/plugin marketplace add miguelperezcolom/eventconductor` and `/plugin install eventconductor@eventconductor` install the `eventconductor` plugin (version = the engine release) with its three skills in any project. The skills moved to `plugins/eventconductor/skills/` — the single copy; `.claude/skills/*` are links to it — and were brought up to 2.49: task handlers (`TaskHandler` + `TaskRegistration`, in a `worker-api` module, hosted by `worker-embedded`, `worker-kafka` or `worker-remote`) as the recommended worker, a transports table and the delivery guarantees, the local runner and debugger beside `spring-boot:run`, real handlers in kit tests, a multi-module scaffold (tasks, app, remote worker), and the embedded-app traps (two `Variable` types, package names, USER_TASK without forms-engine, retries on the 10 s scan). CI checks the marketplace, the manifest and the links; the AI reference files follow. Guide: *Claude Code Plugin*.

### Fixed

- **An empty Spring Boot project with only `workflow-engine` starts and runs processes** (`workflow.mode=embedded`, `workflow.persistence=memory`). Up to 2.48.1 it failed at startup three times over, and the Quick Start did not compile:
  - `FileNotFoundException: jakarta/servlet/Filter.class`: `spring-boot-starter-webmvc` was optional, but the engine is a Spring MVC application in every mode (REST API, webhooks, HTTP workers, consoles) and `mateu-mvc`, a compile dependency, scans servlet filters unconditionally. It is now a regular dependency; `spring.main.web-application-type=none` still runs the engine with no server.
  - `required a bean of type 'EmbeddedTaskExecutor'`, even for workflows without tasks. Without one, the engine now uses a stand-in that serves nothing: an ACTION step stays `PENDING` (as a task nobody consumes does in Kafka mode) until a worker reports or its `timeout` fires, and a warning names the step, workflow and process and says how to provide a worker (an `EmbeddedTaskExecutor` bean, `worker-embedded` task handlers, or HTTP workers). An application's own executor, or `worker-embedded`'s, still wins.
  - `TypeNotPresentException: JdbcTemplate` from the batch-operations job (and the retention purge after it) with memory persistence: they asked for an `ObjectProvider<JdbcTemplate>`, which needs spring-jdbc on the classpath even when no template exists. The database lock moved behind a `SchedulerLock` port, implemented over JDBC only in `workflow.persistence=jpa` (unchanged there).
  - The Quick Start's snippets now have their imports and show the whole `pom.xml`; its worker is a typed task handler bound to the step by id (`worker-embedded`, `TaskHandler` + `TaskRegistration`) instead of a raw `EmbeddedTaskExecutor` that silently received every task, which is kept as a low-level note (and the other guides' embedded snippets now import the right `Variable`: `io.mateu.workflow.dtos.Variable` for events, the engine's `domain.aggregates.Variable` for `UpdateStepExecutionCommand`); the Quick Start also explains what the admin console needs (`workflow.persistence=jpa`, `spring-boot-starter-data-jpa`, `@EnableWorkflowUi`; no Vaadin). They are the sources of the new `examples/empty-embedded`, which CI builds outside the reactor — as a user's project is — and tests on every commit.
- **The runner's debug test no longer flakes on CI.** A REPL answer typed before the run starts reading is retried instead of lost (test only).

## [2.48.1] - 2026-12-12

### Added

- **Keyboard zoom in the graph editor.** Cmd/Ctrl + (or =) zooms in, Cmd/Ctrl − zooms out and Cmd/Ctrl 0 fits the graph, about the centre of the view; the view bar gains − and + buttons. The component exposes `zoomIn()`, `zoomOut()` and `zoomToFit()` for hosts, and the IntelliJ plugin binds the shortcuts on the graph itself, where the IDE's expand/collapse would otherwise take them.

### Fixed

- **A node can go above or left of the others in the graph editor.** Dragging stopped a node at the canvas' top and left edges (layout `x`/`y` were floored at 0), so a step could not be placed above the first one; the same floor applied to a step dropped from the palette. Layout coordinates are plain integers, negatives included, and the canvas follows the graph's bounds.

## [2.48.0] - 2026-12-12

### Added

- **IntelliJ plugin: run a whole workflow.** The graph editor's **▶ Run workflow** and a new *EventConductor: Run Workflow* action (editor and project-view menus) open the execution dock VS Code already had: input variables from the definition, a test run of the editor's current text, the run followed live on the graph (steps, variables, logs, children, history), Stop execution, and Check / Retry for a start whose answer was lost. It uses the test engine from *Configure Test Engine*; the IDE makes every request, and Stop cancels only executions that editor started or opened.
- **IntelliJ plugin: a local engine on the fly.** Run Workflow and Try Step ask where to run — **Local** (an engine the IDE starts itself) or the **remote** test engine — with the project's last choice as the default. Local downloads the engine release's `eventconductor-dev-engine-<version>.jar` once (checked against its published SHA-256, cached per version), runs it with the IDE's own Java on `127.0.0.1` and a free port, in memory, with its output in a Run console; it stops with the project. A project's `eventconductor-dev.properties` (connections, keys…) is added to its configuration. *Tools → EventConductor: Start / Stop / Configure Local Engine* (another version, or a jar of your own).
- **Dev engine jar on every engine release.** `apps/dev-app` has a `local` profile (embedded mode, built-in workers, in-memory H2, no Kafka) and each engine release attaches it as `eventconductor-dev-engine-<version>.jar` with a `.sha256`.
- **Deploy definitions over HTTP.** `PUT /workflow/api/definitions/{id}` publishes a workflow from its YAML/JSON text through the same pipeline as a directory or git import (validation, connector expansion, versioning only when the content changed); `DELETE` archives a definition deployed this way, and deploying it again reactivates it. Off by default (`workflow.deployment.enabled`) and never anonymous: a named deployment API key (`workflow.deployment.api-keys.<name>`, plain or `{sha256}`), or a caller authenticated with HTTP Basic or an OAuth2 bearer token who holds every `workflow.deployment.required-roles` / `required-scopes`. Deployed definitions are recorded under their own provenance source, which imports never prune; deploying over a definition a directory or git source manages is a 409. Each deploy and archive writes an `AUDIT deployment:` log line. Guide: *Deploying Definitions over HTTP*.
- **Orchestrator app: more Basic users and OAuth2.** `eventconductor.security.users.<name>.password` (a BCrypt hash; a clear password is refused) and `.roles` add users beside the admin, and setting `spring.security.oauth2.resourceserver.jwt.issuer-uri` or `jwk-set-uri` also accepts JWT bearer tokens (scopes from `scope`/`scp`, roles from `workflow.security.claims.roles`).
- **IDE plugins: Deploy to Engine.** *EventConductor: Deploy to Engine* publishes the workflow in the editor (unsaved edits included) under its declared id or its file name. IntelliJ: editor, tab and project-view menus and *Tools*, on the local engine or the remote one. VS Code: graph editor title bar, explorer and command palette. Remote engines now also authenticate with OAuth2: client credentials in both IDEs (token cached until it nearly expires) and, in IntelliJ, a browser login (authorization code + PKCE on a loopback redirect, refresh token kept in PasswordSafe).
- **`workflow.test-runs.allow-unidentified`** (default `false`): lets a caller with no identity start IDE test runs, as `workflow.try.allow-unidentified` does for tries — for a local engine without login on `127.0.0.1` (the dev engine's `local` profile turns it on), never for an engine reachable on a network. An identified caller still needs `workflow.test-runs.required-roles`.
- **Plain HTTP calls in the graph editor.** An `HTTP_CALL` step without a connector operation was read-only in the panel ("Edit the http block in the YAML"). It now edits the request field by field: method, connection and path or URL, query and headers, the body (JSON, sent as JSON, or text as `bodyTemplate`; invalid JSON is flagged and not written), the output mapping, success statuses, `errorWhen` and the credential. The connector-operation select also offers **Plain HTTP call (no connector)**, which turns a connector step back into a plain call. In the console, the IntelliJ plugin and the VS Code extension.
- **Step `input` and `output`** on `ACTION`, `USER_TASK`, `RULE` and `PROCESS`, like Camunda's input/output mappings, in the language every template already uses. `input` (name → template) is all the worker, form, rule or child process receives. A whole-value `${…}` keeps its type, the fields of a JSON variable are read directly (`${booking.total}`), and a forEach iteration reads its own item. `output` (name → expression over what the step returned, `result`) is all that reaches the process; a `PROCESS` reads all of the child's variables. Both are optional, and absent means today's behaviour. A value that renders or evaluates to null fails the step. `output` is exclusive with `outputVariables`. An input that reads a sensitive variable must keep a sensitive name, and `sensitiveOutputs` covers `output` keys. The engine and the Maven plugin validate both with the same rules (`IoMappingRules`), and both are in the JSON schema. The graph panel has **Input** and **Output → process variables** tables, and its variable picker also offers the context names (`businessKey`, `now`, `process.id`, `step.id`…). See [Step Inputs and Outputs](/guides/step-inputs-and-outputs/).

### Changed

- **A plain HTTP body accepts a bare `${…}` value** in the graph panel: `{"amount": ${total}}` is stored as `"${total}"`, which keeps its type when rendered (as a quoted one always did).

## [2.47.1] - 2026-12-08

### Fixed

- **A pruned workflow comes back with its file.** When a definition's file returned to its directory or Git repository after the import had archived the definition, the definition stayed archived until someone unarchived it by hand, including across restarts. The next import now reactivates it. A definition an operator archived while its file stayed in the source keeps the operator's archive.

## [2.47.0] - 2026-12-07

### Added

- **Data mapping in the graph editor.** An `HTTP_CALL` step's panel picks a connector operation, its credential, each declared input and the process variable each output goes to:
  - Inputs show their type, a `*` when required, a default placeholder, a missing-required list, and struck-through undeclared keys.
  - A TRANSFORM step's panel edits its `set` entries and `unset` list.
  - Every value has a picker that inserts `${variable}` from the variables the definition writes or reads.
- **`GET /api/workflow-connectors`** (integration-connectors): the editor's connector catalogue (operations, inputs, outputs; no base URLs, headers or credentials), same-origin under the consoles' access rule.
- **IDE plugins**: the VS Code extension and the IntelliJ plugin ship the connector pack and add the project's `*.ecconnector` files to the editor's catalogue.
- **Connector pack, wave 2**: ten more connectors, each with an example definition (none cancels a booking on its own):
  - HubSpot (CRM v3)
  - Salesforce (REST v62.0)
  - Shopify (Admin GraphQL)
  - Zendesk (Ticketing v2)
  - Twilio (SMS and WhatsApp)
  - SendGrid (mail and marketing contacts)
  - Microsoft Outlook (Graph mail and calendar)
  - Notion
  - Airtable
  - Google Calendar

  See the [Connector Pack](doc/src/content/docs/guides/connector-pack.md) guide. Telegram (bot token in the URL path) and PagerDuty Events (routing key in the body) wait for a credential that can be placed there.

- **The console's Integrations menu.** The iPaaS modules bring their pages to the console as a top-level menu, beside "Workflow": **Credentials** (status with a *Needs re-authorisation* badge, who uses each, create, edit — a secret typed is a rotation, secrets never shown — disable, enable, delete, re-authorise; creating an `oauth2_authorization_code` credential lands on the provider's consent link), **OAuth2 apps** (list, register, delete, the credentials granted through each), **Connectors** (every connector loaded, each operation as the `operation:` a step writes, files that failed to load) and **Polling** (each poll trigger's state, *Run now*). Shown by the administration console and the standalone orchestrator, each page only when its module is present, and absent without them. A module adds a page by publishing a `ConsoleMenuEntry` bean; an application embedding `WorkflowMenu` adds the menu beside it with `ContributedMenus.integrations(entries)` (see [Integrations](doc/src/content/docs/guides/integrations.md#the-integrations-menu)).

## [2.46.0] - 2026-12-07

### Added

- **An integration layer (iPaaS) on top of the engine** (INTEGRATIONS-PLAN, phases P1–P9): stored credentials with OAuth2, connectors expanded into `HTTP_CALL` on import with an OpenAPI generator and a bundled pack, polling triggers, `TRANSFORM` and the function library, and trying a step from the IDE. The engine gains only generic primitives; everything else is opt-in modules (`integration-credentials`, `integration-connectors`, `connectors`, `integration-polling`). New guides [Integrations](doc/src/content/docs/guides/integrations.md), [Coming from n8n](doc/src/content/docs/guides/coming-from-n8n.md) and [Integration Examples](doc/src/content/docs/guides/integration-examples.md) (polling trigger → `TRANSFORM` → connector calls → a person decides), a sidebar group *Integrations (iPaaS)*; the pieces below.
- **`TRANSFORM` step: reshape data without a worker.** `set:` (variable name → payload template) and `unset:` (names to remove) compute process variables from the process's state in the step-over that reaches the step — no dispatch, no worker, on the synchronous fast path, like `REPLY`. All or nothing: a value that fails, or renders to `null` (almost always a misspelt variable), fails the step and writes nothing. Lists and maps are stored as JSON text, as a worker's output would be. Names are identifiers, not `__*`, `process`, `step`, `now` or `businessKey`; no `forEach` on a `TRANSFORM`. Validated on import and by `eventconductor:validate` (shared `TransformRules`), in the JSON schema, and drawn in the graph (amber `{ }` node). See [Transforming Data](doc/src/content/docs/guides/transforming-data.md).
- **A function library in every template and guard.** Without a prefix: `map`, `filter`, `find`, `count`, `sum` (exact decimals), `min`, `max`, `sortBy`, `groupBy`, `distinct`, `flatten`, `chunk`, `join`, `keys`, `values`, `pick`, `omit`, `merge`, `formatDate`, `parseDate`, `addDuration`, `lower`, `upper`, `trim`, `split`, `regexReplace` (RE2, linear time), `jsonParse`, `jsonStringify`, `uuid`. A variable that holds a JSON array or object is read as a list or map where one is expected: `${sum(items, i -> i.price * i.qty)}` works on what a worker reported.
- **`urlEncode`, `formEncode` and `base64` in the function library.** `urlEncode` percent-encodes for a path segment, query or form value (a space is `%20`); `formEncode(map)` is an `application/x-www-form-urlencoded` body (nested maps and lists in brackets, `metadata[bookingId]=B-1`, null members left out); `base64` encodes text as UTF-8.
- **Stored credentials** (new opt-in module `integration-credentials`): credentials an operator creates, rotates, disables and deletes at runtime (`/workflow/api/credentials`, MCP read-only tools), encrypted with AES-256-GCM under a per-credential data key wrapped by `workflow.credentials.master-key` (pluggable `CredentialKeyProvider` for Vault/KMS), always bound to the hosts they may reach, audited. `HTTP_CALL` names one with `auth: { credential: NAME }`; `oauth2-client-credentials` tokens are fetched by the store, so the worker never sees the client secret. Standalone HTTP workers resolve over `POST /workflow/internal/credentials/{name}/access` (`workflow.http.credentials.engine-url` + service key). Without the module or a master key, such a step fails with `HTTP_CREDENTIAL`.
- **OAuth2 authorization code for stored credentials** (`integration-credentials`): OAuth2 apps (client registrations — in configuration under `workflow.credentials.oauth2.apps` or created over `/workflow/api/oauth2/apps`, client id and secret sealed like credentials), a consent flow (`POST /workflow/api/oauth2/authorizations` → `authorizationUrl`; callback `GET /workflow/oauth2/callback` with a single-use, expiring, hashed `state` bound to who started it, and PKCE S256) that creates an `oauth2-authorization-code` credential, and `POST /workflow/api/credentials/{name}/reauthorize`. The **engine** refreshes access tokens — one thread per node and one node per credential (row lock, own transaction), rotated refresh tokens kept — and workers only ever receive the access token, in-process or over the internal endpoint. A refused refresh marks the credential `NEEDS_REAUTH`: its steps fail final with `HTTP_CREDENTIAL` and a message saying how to re-authorise. Audited (`authorized`, `refreshed`, `needs-reauth`…), metrics `workflow.credentials.oauth2.refresh` and `workflow.credentials.needs.reauth`, read-only MCP tools `listOAuth2Apps` / `getOAuth2App`; migration `V2__oauth2.sql` in the module's own location. See *Stored Credentials → OAuth2 authorization code*.
- **`errorWhen` and named `errors` on `HTTP_CALL`.** `errorWhen` (JEXL over `{status, headers, body}`) fails a response the status accepted — an API that answers `200` with `ok: false` — with `HTTP_ERROR`, final. `errors: { channel_not_found: { when: ..., retryable: false } }` are checked first, on every response, and fail the step with their name as the error code, retried only with `retryable: true`. `auth: { credential, accepts: [bearer] }` refuses a stored credential of another kind before anything is sent.
- **Connectors** (new opt-in module `integration-connectors`): an `.ecconnector` file describes one HTTP API once — base URL, accepted credential types, typed operations with their request templates, outputs and errors — and an `HTTP_CALL` step names an operation: `http: { operation: slack/chat.postMessage, auth: { credential: slack-acme }, input: {...} }`. The step is **expanded on import** into the plain request, pinned to a version (`slack@1/chat.postMessage`) and titled for the graph ("Slack · Post a message"); what runs is an ordinary `HTTP_CALL`. Connectors load from `connectors/**/*.ecconnector` on the classpath (where a connector pack contributes them) and from `workflow.connectors.directories`; versions coexist. Required/unknown inputs, literal types and the operation are checked on import and by `eventconductor:validate` (shared `ConnectorRules`; `.ecconnector` files in `connectorsDirectory` and on the plugin's classpath); `connector-schema.json`. MCP `listConnectors` / `describeConnectorOperation`, read-only REST `/workflow/api/connectors`. Engine side, generic: a `WorkflowDefinitionExpander` SPI run by every import path (and by IDE test runs), and `http.input` (inputs rendered first; the request's templates see only them, and an input not given is left out of the request). See [Connectors](doc/src/content/docs/guides/connectors.md).
- **Connectors generated from OpenAPI** (new module `connector-generator`, no Spring): `mvn io.mateu.workflow:workflow-maven-plugin:generate-connector -Deventconductor.connector.spec=openapi.yaml -Deventconductor.connector.id=acme -Deventconductor.connector.operations=createReservation,getReservation` — or `java -jar connector-generator-<version>-cli.jar connector import --spec … --id …` — turns an OpenAPI 3.x document (YAML or JSON, a file or an https URL) into an editable `src/main/resources/connectors/<id>.ecconnector`: operations from `operationId`s (method + path without one), inputs from path/query/header parameters and the JSON body's top-level properties (form and text bodies as a `bodyTemplate`), `baseUrl` from `servers`, `auth.types` and OAuth2 `scopes` from the security schemes the chosen operations require, outputs from the 2xx response, named errors from documented 4xx (`429` retryable). Filter by `operations`, `tags`, `paths`; the header says how to create the credential and what was left out. The result passes `ConnectorRules` before it is written, and an existing file (your edits) is never replaced without `force`. A URL is fetched as untrusted input: https only, public hosts only (`allowInternalHosts` to opt in), redirects re-checked, no credentials sent, size and time capped, external `$ref`s never followed.
- **Connector pack** (new opt-in module `connectors`, data only): `.ecconnector` files for Slack (`chat.postMessage`, `chat.update`, `reactions.add`, `users.lookupByEmail`), Microsoft Teams over Graph (channel posts and replies, chat messages), Google Sheets (`values.append` / `get` / `update`), Gmail (`messages.send`, raw RFC 822 with header-injection-safe headers), Jira Cloud (create, read, comment, transition, JQL search), GitHub (issues, comments, workflow dispatch) and Stripe (customers, payment intents — charge or hold, capture, release — and refunds), written against each vendor's API: named errors for the failures worth telling apart, rate limits retried, sends and appends that are not idempotent not retried blindly, Stripe retries made safe by the step's `Idempotency-Key`. With `integration-connectors`, a step names `stripe/paymentIntents.create`; added to the Maven plugin's dependencies, `eventconductor:validate` checks steps against it. An example definition per connector in `modules/connectors/examples`. See [Connector Pack](doc/src/content/docs/guides/connector-pack.md).
- **Polling triggers** (new opt-in module `integration-polling`): a trigger with `poll: {every, http, items, itemId, cursor, initial, maxItems}` starts one process per new item of an API that cannot push. The poll is executed by the HTTP worker as the built-in task `http-poll@1` (same SSRF guard, connections and auth, `{ credential }` included) — the engine never calls out. Cursor and seen items per trigger in the engine's database (own migrations, `flyway_polling_history`), cluster-safe claim with a lease, exponential back-off and an incident after repeated failure, shown on the Events page; `/workflow/api/poll-triggers` lists and runs them. Validated on import and by `eventconductor:validate` (shared `PollTriggerRules`) and in the JSON schema. Generic engine hooks: detached tasks (`DetachedTaskHandler`), `InboundEventService.receiveForTrigger`, `TriggerHealthProvider`. See [Polling Triggers](doc/src/content/docs/guides/polling-triggers.md).
- **Try a step** (`POST /workflow/api/try/step`, off unless `workflow.try.enabled`): one step of a definition you are editing, against sample variables, outside any process. `render` validates the definition as an import does and shows what the step would send — the HTTP request (credential headers redacted, inline `auth` reduced to its `${secret:…}` references), the LLM prompt, the event a `PUBLISH_EVENT` would publish, what a `TRANSFORM` writes, a `RULE`'s inputs — with no side effect. `execute` runs an `HTTP_CALL`, `LLM_CALL`, `TRANSFORM` or `RULE` synchronously through the same handler a process uses (new `TaskTrialRunner` port in `shared`, served by `worker-api`'s task registry and `rule-runtime`; handlers report what they sent and received through `TaskContext.observe`), so the HTTP worker's host and credential rules apply; no process, outbox, retry or compensation; answers the response, the variables the step would write and the duration. Needs `workflow.try.required-roles` (default: the operations roles; none refuses everyone), rate-limited per caller (`workflow.try.rate-limit-per-minute`, 30); `workflow.try.allow-unidentified` for a local engine without login. On in the `dev-app` and the compose demo. The VS Code and IntelliJ plugins put a ▶ on each step, read samples from `<name>.ec.samples.yaml` (and create it), chain the last try's output into the next, and show what was sent beside what came back. See [Trying a Step](doc/src/content/docs/guides/trying-a-step.md).
- **Polling a connector operation.** A polling trigger's `poll.http` can name `operation: jira/issues.search` with `input`, expanded on import like a step's (no `output`/`retryOn`); the operation's `errorWhen` and named errors fail the poll, which backs off. `eventconductor:validate` checks the operation and its inputs.
- **Trying a poll trigger's call**: `POST /workflow/api/try/poll {definition, triggerId, cursor, mode}` renders the poll's request or executes it through `http-poll@1`, answering the items it would find and the next cursor — nothing marked seen, no process started. Trying a step now expands connector operations first, as an import does.
- **Generated connectors form-encode form bodies** with `formEncode`, optional fields included (left out when not given).
- **▶ Try poll in the IDE plugins.** VS Code (CodeLens *▶ Try poll*) and IntelliJ (gutter icon) put the try action on every trigger with `poll:` too, through the same Try Step command and result view, calling `POST /workflow/api/try/poll` in render or execute mode. Instead of variables a poll takes a cursor: a sample's `cursor` in `<name>.ec.samples.yaml`, none (a first poll), or the next cursor the last executed poll of that trigger left.

### Changed
- **Form bodies keep the declared field order.** `formEncode` sends members in the order they are written — the map literal in a template or a connector's `bodyTemplate`, a map in the definition's YAML, JSON as parsed — so the same body renders to the same text every time (it used to fall back to name order). Map literals in expressions are now insertion-ordered (`LinkedHashMap`) everywhere, which also fixes the member order of `jsonStringify` and `TRANSFORM` output built from them; a connector operation's rendered inputs keep their order too.
- **The standalone orchestrator image and the `dev-app` include the integration modules** (`integration-credentials`, `integration-connectors`, `connectors`, `integration-polling`). The credential store stays off until `workflow.credentials.master-key` is set (`WORKFLOW_CREDENTIALS_MASTER_KEY` in `apps/docker-compose.yml`); the polling and credential tables are created by the modules' own migrations (`flyway_polling_history`, `flyway_credentials_history`).
- **Lambdas in expressions, only as arguments of the function library.** `i -> i.price` is now accepted inside a call to a library function and refused anywhere else — called directly, in a list or map literal, passed to a method, returned from a lambda, or as a `function(x) {…}` literal — so no expression can recurse or loop. The check (`LambdaGuard`, in `definition-analysis`) walks JEXL's parse tree and is shared by the engine and the Maven plugin. Templates now also turn a stack overflow while evaluating into an ordinary template error, as guards already did. Rule expressions are unchanged.

## [2.45.0] - 2026-12-05

### Added
- **Apache Camel endpoints as tasks (`worker-camel`).** A new opt-in module: each endpoint under `workflow.camel.endpoints.<name>` (a Camel URI, `in-only` or `in-out`, the body variable, header templates, the result variable, a timeout) is served as task `camel-<name>@1`, so an ordinary `ACTION` step talks SFTP, JMS, AMQP, MQTT, SOAP or any of Camel's components — added by the application — or runs a route of its own (`RouteBuilder` beans, `direct:`). The URI lives in the worker's configuration, never in a definition. A missing variable fails the step at once; what the endpoint throws, or a reply later than the timeout, is retryable. Camel 4.22 (LTS) runs inside the worker on plain camel-core, with no Camel Spring Boot dependency, and starts only when endpoints are configured. The engine does not change. See [Integration over Apache Camel](doc/src/content/docs/guides/camel-integration.md); the plan is [CAMEL-HOP-COVERAGE-PLAN.md](CAMEL-HOP-COVERAGE-PLAN.md).
- **Apache Camel consumers as starting sources (`trigger-camel`).** A new opt-in module: each trigger under `workflow.camel.triggers.<name>` is a Camel route `from(uri)` whose messages reach the engine as domain events (destination, type, `data.body` parsed when JSON, `data.headers`), so definitions start or feed processes from JMS, AMQP, MQTT, SFTP, IMAP… with their ordinary `triggers:`. Exactly-once per message through the engine's receipts: the id is a configured header, Camel's message id, or — for the file components, whose message id changes per poll — name, length and modification time. The hand-over is synchronous, so a message the engine could not take is not acknowledged. Uses the application's (or worker-camel's) `CamelContext`, otherwise its own; nothing starts without triggers. The engine does not change.
- **XML and CSV payloads for Camel endpoints and triggers.** `format: xml | csv` (besides `json` and `text`): an endpoint writes the body variable as an XML document (root `xml-root`) or as CSV with a header row and reads the reply the same way; a trigger reads an XML or CSV body into `data.body`. A variable that holds JSON text is converted (process variables travel as text). XML is parsed with DTDs and external entities off (no XXE). A body that does not fit its format, or an unreadable reply, fails the step without retrying (`BAD_BODY`, `BAD_REPLY`).
- **Rate limit per Camel endpoint.** `workflow.camel.endpoints.<name>.rate: 20/s` (or `/m`, `/h`) spaces the sends to a partner evenly; excess sends wait their turn, and one that would wait longer than the endpoint's `timeout` fails, retryable. Per worker instance.

## [2.44.0] - 2026-12-04

### Added
- **Batch data automation (coming from Salesforce Automation Studio).** Four new opt-in modules turn Automation Studio's activities into tasks an ordinary `ACTION` step runs, configured on the worker side by name (no SQL, path or host in a definition): **`worker-sql`** — SQL Query and Verification as `sql-<job>@1` (named datasources, parameters bound from process variables, target table overwrite/append, row-count output and `verify` bounds); **`worker-files`** — Import, Data Extract and File Transfer as `files-<job>@1` over named file locations; **`trigger-files`** — File Drop: a file settling in a watched directory starts a process (exactly once per file through the engine's receipts, optional claim by move); **`worker-mail`** — Send Email as `mail-<template>@1` over SMTP, with templates, allowed recipient domains and attachments from a file location. The engine does not change. See [Batch Data Automation](doc/src/content/docs/guides/batch-data-automation.md) and `AUTOMATION-STUDIO-COVERAGE-PLAN.md`.

### Changed
- **Spring Boot 4.2 and Spring Cloud 2026.0.** The engine, the standalone apps and the generated task modules move from Spring Boot 4.1.2 / Spring Cloud 2025.1.4 to 4.2.0 / 2026.0.0. The two go together: Spring Cloud Stream 2026.0's Kafka binder needs a class that only Boot 4.2 has. Boot 4.2 removes `org.springframework.boot.env.EnvironmentPostProcessor`, so the engine's environment post-processors (and their `META-INF/spring.factories` keys) now implement `org.springframework.boot.EnvironmentPostProcessor`, available since Boot 4.0 — an application that registers its own post-processor under the old key must move it too. The standalone apps drop their Jackson 3.1.7 override: Boot 4.2's BOM already brings 3.1.8.
- **Dependencies.** Testcontainers 2.0.5, PostgreSQL JDBC 42.7.15, Tomcat websocket 11.0.29 (aligned with core and el), gRPC 1.86.0, lz4-java 1.15.0, re2j 1.9, central-publishing-maven-plugin 0.12.0, exec-maven-plugin 3.8.0.

### Fixed
- **`SECURITY_ENABLED=false` no longer starts up saying the application is protected.** The standalone apps' filter chain permits every request under that setting, but it counted as protection, so the startup line read "Protected by the application's Spring Security", at INFO. It is now a warning that says the consoles, and the REST API when no api key is set, are open. Who gets in does not change.

### Build
- CodeQL action 4.39.1 (init and analyze on the same version); the Python SDK tests run on Ubuntu 24.04, which still carries Python 3.9; `actions/checkout` 7.0.1, `actions/setup-python` 7.1.0, `docker/login-action` 4.7.0.

## [2.43.0] - 2026-12-03

### Added
- **AI usage and cost accounting.** Every step that calls a model — `LLM_CALL`, `AGENT`, or any worker that reports the reserved `__usage` reply variable (with a completion or a failure) — is recorded in an AI usage ledger: one record per step attempt and model, with input/output/cached tokens and the cost, stated by the reporter or priced from the new `workflow.ai.pricing` table (per million tokens, longest model prefix wins). Failed attempts and late replies count; a redelivered reply does not. `__usage` never becomes a process variable. Exposed as an *AI usage* tab on the process page, `GET /workflow/api/processes/{id}/ai-usage` and `GET /workflow/api/ai-usage/summary`, the MCP tools `getProcessAiUsage` / `getAiUsageSummary`, the Micrometer counters `eventconductor.ai.tokens` / `eventconductor.ai.cost`, and OpenTelemetry `gen_ai.*` attributes on the step spans. `llm-call@1` always reports its usage; `TaskFailure.reporting(...)` reports variables with a failure; the test kit gets `LlmStub.withUsage(...)` and `WorkflowTestRuntime.aiUsage(...)`. New table `ai_usage_record` (Flyway `V63`, purged with its process). See [AI Usage and Cost](doc/src/content/docs/guides/ai-usage-and-cost.md); the design and the next phases (evaluation, RAG ingestion, MLOps templates) are in [design/ai-features.md](design/ai-features.md).

### Changed
- **Mateu 3.0.13.** The consoles, the standalone orchestrator, the examples, the testbench and the demo services move on to Mateu 3.0.13, the latest 3.0.x patch release.
- **Mateu 3.0.0 (GA).** The consoles, the standalone orchestrator, the examples, the testbench and the demo services move from Mateu 3.0-beta.67 to the 3.0.0 release. The demo shell stays on 3.0-beta.51 (it still signs in through `@KeycloakSecured`).

### Fixed

## [2.42.1] - 2026-11-15

### Changed
- **Examples: an unpaid balance is never released automatically.** In `examples/video-series`, `balance-reminder`'s payment deadline (the day before check-in, 12:00) no longer routes straight to *release the room*: it routes to a final notice to the guest and a short grace period, and if the balance is still unpaid a front-desk `USER_TASK` (*Unpaid balance — decide*) chooses — release, extend (balance due at check-in) or paid at the desk. The room is released only on that decision. Tests, the app README and video chapter 8's sources (narration EN/ES, excerpt and emphasis) follow.

### Fixed
- **Console: a process page redrawn after an operation keeps its header.** When an operation changed the actions on offer or the conditional tabs (Complete step with a reason, the first manual operation, a process completing), the process detail redrew itself as a bare form of its view model: no back arrow by the title, and *Cancel process* moved to the left of the toolbar. The redraw now asks the Processes crud for the page and gets it from the same code the route draws it with (Mateu's view page, re-rendered in place), so it is the page a fresh load shows.
- **Console: the Operations tab appears with the first manual operation.** On a running process, the refresh after an operation's dialog repainted the values only, so the tab bar kept the tabs of the render before: no *Operations* tab until a full reload. The process detail now redraws whenever the set of conditional tabs and header fields changes (Operations, Updates, Reply, invocation, continued from/as), as it already did for the toolbar actions.
- **Console: the operation dialogs no longer promise your name in the audit trail.** The *Reason* help of Complete step, Set variables, Retry from step, Migrate, Reveal variable, Retry incident and the batch-operation form said the reason is "recorded with your name"; without a login (an `allow-anonymous` setup) the audit row reads *by anonymous*. It now says the reason is recorded in the audit trail together with who did it. The workshop modules 6 and 7 and video chapter 11's narration (EN/ES) say the same.
- **Console: a styled 403 page instead of a bare one.** When the consoles refuse a browser (no Spring Security filter chain and `allow-anonymous` off), the page is now a short explanation in the console's look, light or dark following the browser: you're not allowed to see this console, how to get in (no extra role needed), the switches for whoever runs the app, and a link to [Secure by default](doc/src/content/docs/guides/security-defaults.md). It is static — nothing from the request is echoed — sent with `Cache-Control: no-store` and a restrictive `Content-Security-Policy`, and the status is still 403. Only requests that ask for `text/html` get it: MCP (`/sse`), `GET /rules` and Mateu's action calls keep the plain JSON refusal, and the engine API (`/workflow/api/**`) keeps its own 401.

### Documentation
- **Deadlines route to a person, not to a cancellation.** The `deadline` examples in [Scheduling and deadlines](doc/src/content/docs/guides/scheduling-and-deadlines.md) and [Domain-event triggers](doc/src/content/docs/guides/domain-event-triggers.md) route an unpaid booking to `front-desk-review` instead of `cancel-booking`.

## [2.42.0] - 2026-11-14

### Changed
- **Breaking for custom webhook providers:** `io.mateu.workflow.webhook.WebhookProvider` is now `WebhookDeliveryProvider` (see *Fixed*: the webhook gateway can be embedded beside the engine). Rename the interface in your own providers.

### Added
- **`compensate: true` on an `END`: compensation on a business decision.** Compensation is the mechanism; who decides to trigger it is your business rule. Until now only a failure triggered a saga rollback, so a flow that had to undo what it did because somebody *decided* so — the guest cancelled — had to fail a step on purpose. An `END` with `compensate: true` rolls the process back where the decision is: what is still in flight is cancelled (a running child `PROCESS` rolled back), every compensable step that completed is compensated newest first (a forEach's completed iterations once each, its failed ones not at all; work that completes after its cancellation too), and the process ends `COMPENSATED` (`COMPENSATION_FAILED` if a compensation fails), also when there was nothing to undo. Not counted as a failed process; the reason is on the process (`rollbackReason`) and in the `END`'s log. A child that ends this way fails its parent's `PROCESS` step. Validated by the engine and `eventconductor:validate` (`END` only, not beside `compensateAbandoned`), in the JSON schema, and in the graph editor's panel (a **Compensate (roll back)** checkbox; the node carries BPMN's compensation marker). See [Retries, Timeouts & Compensation → Compensation on a business decision](doc/src/content/docs/guides/retries-timeouts-compensation.md#compensation-on-a-business-decision).
- **Diagram minimap folds away.** The minimap's **×** folds it into a small map button (remembered per browser); the button brings it back. Styled with the graph's `--ec-*` tokens, so it reads the same in the VS Code and IntelliJ webviews.
- **Workshop: approve in the browser.** The workshop console mounts the forms engine's `FormsOperationsMenu` beside `WorkflowMenu`, so a manager's approval is **Forms → Tasks → Run → Claim → Complete**. A laptop-only user switch, `GET /dev/act-as/manager` (and `/dev/act-as/nobody`), makes the browser *mia* of `front-desk-managers` by leaving an unsigned token in the console's sign-in cookie; it answers only with `workflow.security.trust-forwarded-token=true` and only to a loopback address. Module 6 shows the form path; `scripts/approve.sh` stays as the alternative.
- **`examples/video-series` — the series app.** What the EventConductor video series records beyond the workshop: the same hotel, embedded on JPA/H2 with the console and the forms console, and one runnable definition per step type the series shows — TIMER on a business moment and a `deadline`, WAIT_FOR_MESSAGE / SEND_MESSAGE between processes, FORK / AND and XOR JOIN (a race with `compensateLosers`), CHOICE, forEach over a named PROCESS, `repeat` and `loopBack`, PUBLISH_EVENT, REPLY with synchronous invocation, CONTINUE_AS_NEW, a schedule (`cron.yaml`), an event trigger (`events.yaml`) fed by the generic webhook, and an **AGENT step that runs for real** against a demo stand-in agent catalogue (`WorkflowAgentCatalogue` bean) and runtime (a `run-agent@1` task handler, deterministic rules instead of a model). Every definition is tested with the test kit (scenarios as data, coverage floors, `eventconductor:verify` bound in the pom) and the whole app end to end. Also: `scripts/seed.sh` (waiting, completed, compensated and failed processes, so no console screen is empty), a scripted, deterministic MCP client (`scripts/mcp-demo.mjs`: real JSON-RPC to `/sse`), and a `docker compose --profile observability` with Prometheus, Grafana (a provisioned EventConductor dashboard over the engine's metrics) and Jaeger, with tracing switched on by the app's `observability` profile.
- **Docs: [Secure by default](doc/src/content/docs/guides/security-defaults.md)** — what the engine refuses until told otherwise (anonymous API, console and MCP callers; secrets from the environment; credentials to arbitrary hosts; unverified tokens; sensitive variables without keys), the switch for each, and which ones are laptop-only.

### Fixed
- **Console dialogs taller than the screen: Migrate…'s Reason and Preview were out of sight.** On a 1280×720 layout (a 1920×1080 screen at 150 %) the **Migrate…** dialog was taller than the page: the step mapping grew with every step of the process, so the mandatory **Reason** and the **Preview** and **Migrate** buttons sat below the fold, inside a dialog that scrolls as a whole. The dialog now puts the reason right after the version, and the dry run's result, the variables and the step mapping in a region that scrolls on its own, with a bounded height, so the reason and both buttons stay on screen. **Preview** writes its result into that region (the **Dry run** field, on top of it) instead of a toast that faded. The other operation dialogs got the same treatment where they could grow — **Migrate instances…** (the two versions side by side), **Set variables** and **Complete step** (the variable rows scroll) — and none of them repeats its header as a second title inside any more. Mateu's dialog has no fixed header/footer or scrollable body yet ([mateu#1244](https://github.com/miguelperezcolom/mateu/issues/1244)); this keeps the dialogs short instead.
- **Forms → Tasks: the Run button was off-screen.** A task row's **Run** was the grid's last column, past the right edge of a 1920px-wide page, so acting on a task meant scrolling the grid sideways first. It is now the first column (after the selection checkbox).
- **Diagram: the graph did not follow its container.** Hiding VS Code's Explorer after a file was open widened the panel, but the graph kept the fit made for the narrower one, with nodes left off-screen or huddled to one side. The graph now fits itself again when its host changes size (console, VS Code and IntelliJ) — unless you have zoomed or panned by hand, in which case your viewport is kept; **Fit** hands it back. Opening the step panel, which narrows the canvas but not the host, does not re-fit.
- **An `XOR` join (or an `END`) fed straight from a `CHOICE`'s branch never went on through its other links.** A step with a link from a `CHOICE` was gated as a whole on being the branch that `CHOICE` picked; its other links were not looked at. So `preconditionStepIds: [notify-guest, guest-decision]` — everything booked, or the guest's default answer — was a branch not taken whenever `guest-decision` took another branch *or never ran at all*, and the process completed around it, silently skipping the join and what came after it. A link from a `CHOICE` now counts as one link among the step's others: satisfied only when the `CHOICE` picks this step (its guard, the longest-first order and the latch are unchanged), and the step's own merge (`XOR`/`END`: any one link; anything else: all of them) decides. The hotel-booking examples (workshop modules 3 and 6, the series app) no longer need the *Confirm the rooms kept* step that worked around it.
- Mateu 3.0-beta.67: the console's cached page layouts are kept per app and per build, so a different Mateu app served earlier on the same address no longer causes a "not allowed" (403) message on every page; a cached screen the server refuses recovers on its own.
- **Diagram: a loop's step whose next pass was cancelled read as skipped.** A step a `loopBack` ran once and whose next pass was cancelled (the CHOICE took the other way out, e.g. `prepare-room`'s `fix-issues` for a room with issues) was drawn grey, like a step that never ran. It now shows as completed — tick, number, start time of the pass that ran — with a small grey bar beside the tick and a *RUN 2 CANCELLED* chip on its card.
- **Diagram: a USER_TASK's card listed the engine's variables.** The card showed `__task` (raw assignment JSON) and `formId` among the step's variables. Engine-internal variables (`__*`, and a USER_TASK's `formId`) are no longer listed on any step card; a USER_TASK's card says its **Form**, **Assignee** and who it is **Offered to** instead.
- **Diagram: clicking a step closed the card hovering opened.** In a process (monitoring) view a click now pins the step's card open; a second click on the step, a click on the empty canvas or Escape unpins it. Hovering another step still shows that step's card while the pointer is on it.
- **The Forms menu read "Tasks v 2".** Mateu humanised the field name `tasksV2`. The entry (and its page title) is now **Task inbox**; the route, `/forms/tasksV2`, is unchanged.
- **Steps tab: retries were invisible.** A retry reuses the step's execution, so a step that failed twice and then succeeded read like one that never failed. The Steps tab has an **Attempts** column — `3/3` for the third attempt of a step with `retries: 2`, `1` for a step that declares none.
- **Diagram: a route reached only through `onTimeoutStepId` was drawn as a `false` guard.** The `false`-guarded precondition that anchors an on-timeout branch was drawn as a second line with a *◇ false* chip beside the on-timeout edge. Only the on-timeout edge is drawn now (amber, dashed), with a **⏱ timeout** chip — its duration when the step has a `timeout`, *deadline* when it has a `deadline`. The diagram-side counterpart of #665.
- **Compensation rows read `item 0`, `item 1`.** The runs of a compensation that undoes a forEach's iterations now carry the label of the iteration they undo — the Steps tab reads `cancel-room-booking · Room 101`, and so do the diagram's lanes and the Errors tab. Messages, the *Complete step* picker and the migration log name an iteration by its label too (`Iteration 1 (Room 102)`, `first failure: Room 102`).
- **The minimap covered nodes.** At 1280×720 the fitted graph put its right-most step (the END) under the minimap. Fit now keeps every step clear of the minimap — or of its folded button — fitting the graph beside or above it when a centred fit would not.
- **A task's form answered "Not found." in a console mounted at the root.** An embedded application whose `@UI("")` mounts `FormsOperationsMenu`/`FormsMenu` as `forms` listed its tasks at `/forms/tasks`, but **Run** led to `/forms/task/{id}`, registered only under `/_forms` and `/_forms-admin`. The root mount now resolves both.
- **Task inbox:** the *Overdue* column drew an empty dot on every task that is not overdue or escalated; it is blank now.
- **The webhook gateway can be embedded beside the engine.** Its provider interface was called `io.mateu.workflow.webhook.WebhookProvider`, the name of the engine's git-import enum in `shared`, so an application with both on the classpath failed to start (`IncompatibleClassChangeError`); the interface is now `WebhookDeliveryProvider` (a provider of your own implements that name instead). And `WebhookController`, met by the engine's component scan of `io.mateu.workflow`, is now skipped where the gateway's auto-configuration is off (a test without a web server, `workflow.webhooks.enabled=false`) instead of failing the context for want of its properties.
- **A process started right after boot no longer gets a 404 for its definition.** The classpath and directory imports of workflow definitions and task contracts (and the git import of task contracts, which they resolve against) ran as `ApplicationRunner`s, i.e. after the HTTP connector was already accepting requests; a start in that window was told the definition did not exist. They now run synchronously in a lifecycle phase before the web server (and Kafka listeners) start, so the definitions are in place by the time a request can arrive. The git import of workflow definitions stays in the background of startup; until it and the other runners finish, readiness is down and a start (or synchronous invocation) of a definition not loaded yet is answered **503 with `Retry-After`** instead of 404.
- **`eventconductor:validate` no longer warns `Unknown keyword $defs` / `Unknown keyword deprecated`** on every build, nor does the engine when it loads its schemas. The bundled schemas declare draft-07 but use those two later keywords; the validators (Maven plugin, workflow-definition, form and rule validators) now load them with a draft-07 dialect that registers both as annotations (`DefinitionSchemas` in `definition-analysis`). Validation is unchanged: real violations, including through `$ref`s into `$defs`, still fail, and a genuinely unknown keyword still warns.
- **An XOR join with `compensateLosers` has exactly one winner.** When both branches completed before the join was evaluated — on the embedded engine's default single worker thread, always — both counted as winners: neither was compensated, and the slower branch's outputs overwrote the winner's variables. Now the winner is the branch whose link step completed first (earliest completion; at the same instant, the first in `preconditionStepIds`), every other branch — completed or still running — is a loser and is cancelled / compensated, and a loser's outputs are discarded: once another branch has reached the join, what a losing step reports (worker variables, `HTTP_CALL` output, a message payload) stays on its own run, where its compensation reads it, and is not written to the process.
- **No more "has 2 outgoing flows but is not a FORK" warning for the documented `onTimeoutStepId` pattern.** The edge from a step to its own on-timeout branch (the `false`-guarded route of a wait with a deadline) was counted as a second flow out of the step; it is the route taken on timeout, and is now excluded from that check like compensation anchors are.
- **IDE plugins: a graph edit no longer rewrites the whole file.** One palette drop in the VS Code or IntelliJ graph (or form) editor used to dump the definition over the file — every YAML comment gone, values re-quoted, a `layout:` block added. Edits are now written back as the smallest text change: the new value is diffed against the file's own syntax tree and only the nodes that changed are touched (a scalar keeps its quoting, a removed step goes with its comment lines, a new step is appended at the file's indentation, steps are matched by `id`); everything else stays byte-identical, and the document receives only the span that changed. A click that selects a node no longer writes a `layout` block: positions are recorded only when a node is actually dragged, and moving one node of an arranged graph changes only its `x`/`y` lines. Both plugins share the code (`plugins/vscode-eventconductor/src/yamlEdit.ts`, bundled into the IntelliJ webviews; js-yaml is gone from them).
- **VS Code: *Run Workflow* is in the explorer menu of `*.ec.yaml` files.** The menu entry matched only the `.ec` extension; it now appears for every workflow file name — `*.ec.yaml` (recommended), `.ec`, `*.workflow.yaml` and the `.yml` twins.

### Documentation
- **The hotel booking tells a realistic story: the guest decides.** In the workshop (`examples/workshop-hotel-booking`), the series app (`examples/video-series`) and their docs, a room the hotel cannot book no longer cancels the rooms already booked behind the guest's back. Modules 3, 4 and 6 keep what was booked (`onIterationFailure: continue`), ask the guest (`WAIT_FOR_MESSAGE guest-answer`, `scripts/answer.sh`), let the fake hotel offer an alternative (`GET /fake/hotel/alternatives`), remind and then hand the decision to the front desk (a `guest-follow-up` USER_TASK) when nobody answers — never auto-cancelling — and undo the booking only on an explicit `cancel`, with an `END` `compensate: true`. Compensation is still taught, as the guest's cancel path; *When undoing on its own is right* (and the test-only `rooms-booking-all-or-none` flow with `compensateAll`) covers the technical all-or-nothing case. Tests, scenarios, coverage and the testing pages, `why-a-process-engine`, the video-series plan and the chapter 1 and 4 scripts follow; pilots 1 and 4 must be re-recorded.
- **`*.ec.yaml` is the recommended name for a workflow definition.** The docs, the workshop and its
  project (`examples/workshop-hotel-booking`), the testbench apps, the local demo stack, the IDE
  plugins' examples, the promo video and the AI reference/skills now name definitions
  `hotel-booking.ec.yaml` — plain YAML to every tool, opened by both IDE plugins in the graph editor
  with schema validation. `.ec`, `*.workflow.yaml` and plain `.yaml`/`.yml`/`.json` stay supported
  and documented as alternatives; the ids are unchanged (each file declares its `id`, and
  `order.ec.yaml` derives `order` exactly as `order.ec` does). Forms, rules and task contracts keep
  `.ecform`/`.ecrule`/`.ectask`.

## [2.41.0] - 2026-11-14

### Added
- **Workflow coverage in the test kit.** Every `@EventConductorTest` test records which steps its processes ran and which routes they took — CHOICE branches, guarded links, timeout routes (`onTimeoutStepId`), compensations, loop-backs and plain links — for every definition the engine knows (inline `PROCESS` bodies included; one no test starts shows 0%). After each test the report of the run so far is written to `target/eventconductor-coverage/`: `coverage.txt` (a table per definition, then everything not covered) and `coverage.json`. `WorkflowCoverage.current().report()` returns it in a test; `-Deventconductor.coverage.enabled=false` turns it off, `eventconductor.coverage.directory` moves it.
- **Scenarios as data.** A test case as a YAML/JSON file: the definition to start, its variables, how tasks (`tasks` by task id or topic, `steps` by step id), `http`, `llm` and `agents` answer — in order, or the first answer whose `when` (JEXL over the task's variables) holds, with `${…}` filled in — what happens next (`then`: `advanceTime`, `sendMessage`, `completeUserTask`, `completeTask`, `failTask`, `publishEvent`, `update`, `cancel`) and how it must end (`expect`: `status`, `passedSteps`, `notPassedSteps`, `waitingAt`, `variables`, `missingVariables`, `publishedEvents`, `reply`, `invocations`). Run every scenario of a directory as its own test with `@ParameterizedTest @ScenarioSource("src/test/scenarios")` + `runtime.run(scenario)`, or from a `@TestFactory` with `runtime.scenarios(...)`. New: `Scenario`, `ScenarioSource`, `WorkflowCoverage`.
- **`eventconductor:verify` — every check in one goal.** `validate`, then `check-migration` (when `-Deventconductor.migration.from=<ref>` is given), then the workflow coverage against `minStepCoverage` / `minBranchCoverage` (`-Deventconductor.coverage.minSteps|minBranches`); every check runs and the build fails once with what each found. Bound to `verify`, after the tests, so CI is one `mvn verify -Deventconductor.migration.from=origin/main`. The workshop project binds it (with floors of 90% steps, 75% branches), its CI workflow uses it and uploads the coverage report, and it gains `ScenariosTest` with nine scenarios in `src/test/scenarios/` (the approval flow of module 6, the HTTP compensation of module 4); the workshop's *Automate it* page shows each check catching something.
- **Doc examples:** every workshop page (`doc/src/content/docs/workshop/**`) and `guides/loops-and-multi-instance.md` are now schema-checked by `AiReferenceExamplesTest` / `AiReferenceExamplesEngineTest`; the loopBack example's steps got the `name` they lacked.
- **Test kit: compensation assertions.** `assertThat(process).hasCompensated("charge", "reserve")`, `hasNotCompensated(...)`, `hasCompensatedInOrder("charge", "reserve")` (the compensated steps, in the order their compensations ran — the newest first) and `hasNoCompensations()`. A failure lists every compensation that ran, what it undid and how it ended.
- **Test kit: forEach iteration assertions.** `assertThat(process).iterations("rooms")` → `hasSize(n)`, `allCompleted()`, `hasCompleted(...)`, `hasFailed(...)`, `hasOnlyFailed(...)`, `hasNoFailures()`, `hasCompensated(...)`, `hasCompensatedInOrder(...)`, `hasNoneCompensated()`, and `iteration(ref)` → `hasStatus`, `isCompleted`, `isFailed`, `isCancelled`, `hasOutput(name, value)`, `hasItem(item)`, `wasCompensated()`, `wasNotCompensated()`. An iteration is named by its index, its `forEach.label` (`"Room 102"`) or its item.
- **Test kit: readable iterations in failure messages.** Iterations are named by index and label — `#2 "Room 900"` — or by item (`#1 room=2`), never by an execution id; a failed process assertion lists a forEach's iterations under their step, in index order.
- **Test kit: escalation assertions.** `hasEscalated("approve")`, `hasEscalated("approve", 2)` and `hasNotEscalated("approve")` for a USER_TASK's `escalation`; a failure lists each level, its `after`, its action and whether it fired.
- **Test kit: per-iteration HTTP stubs.** `whenHttpCall("book").whenIteration(1)`, `.whenItem(predicate)`, `.whenItemHas("number", "102")` and `.whenRequest(predicate)` return a scoped stub with answers of its own (consumed and repeated on their own, so each item can have its own retries); a call no scope matches gets the stub's own answers.
- **Test kit: stubbed LLM answers are validated against the step's `responseSchema`.** A `thenAnswer` the schema refuses fails the step (`LLM_STUB_INVALID`, not retried) and the test, naming the stub and the schema's errors; `runtime.stubProblems()` lists them. `thenInvalidAnswer(text)` stubs a bad model answer on purpose: `LLM_INVALID_OUTPUT` with the errors, retried, as in production. A test that relied on `thenAnswer("not json")` to exercise that path now uses `thenInvalidAnswer`.
- **Test kit: `whenTask(stepId)` matches a USER_TASK and the other built-in steps by their id.** Their task id is the engine's (`complete-form`, `http-call` …), so `whenTask("approve")` silently matched nothing and the task waited; a step that names no task of its own is now matched by its step id, as the guide said (`whenTask("complete-form")` still matches every USER_TASK). The guide also spells out two Mockito differences: stubbing the same step again appends answers, and answers are counted across every process and forEach iteration of the test.

### Fixed
- **Console in two languages.** On a browser set to another language, Mateu's own words (*Nuevo*, *Buscar*, confirmations, toasts) followed `Accept-Language` while the engine's pages are English. The console now answers its own language to Mateu — English by default, `workflow.ui.locale` to change it, `auto` to follow the browser. An application with its own Mateu `Translator` keeps choosing.
- **The process list mixed in the child runs of PROCESS steps** (one per forEach item, business key `parent:<step execution>`) and had no business-key column. It now lists top-level processes, with a **Business key** column; the **Include child processes** filter brings the children back. Answered in the store on JPA (`parent_step_execution_id is null`), in memory, and by the process index (JPA and JDBC stores, by the `parent:` key) — `ProcessListingFilter.topLevelOnly`, `ProcessIndexRepository.search(…, topLevelOnly, …)`; a custom index store that does not implement it declines and the listing is answered from the write side.
- **A parent's Errors tab did not say why its child failed.** A failed PROCESS step (a forEach iteration over PROCESS above all) only logged "1 of 2 iterations … failed" on the parent; the reason was in the child's log. The Errors tab now lists the error lines of the child runs its failed steps started (and of theirs, three levels deep), against the step that started them — `rooms · Room 900 › create-room-booking` — and has a **Step** column.
- **Stale toolbar after an operation.** After *Complete step* (or any change that finished the process) the detail repainted its values but kept the buttons of the previous render — *Complete step*, *Cancel process* on a completed process. A refresh whose actions on offer changed now redraws the view.
- **`/workflow/batch-operations` answered 404.** The console's multi-word pages live at camelCase routes named after their menu fields (`batchOperations`, `eventTriggers`, `receivedEvents`) while the REST API and the docs spell them in kebab case. A browser asking for a page by the kebab-case name is now redirected (301) to the route; the API is untouched.
- **forEach badge on the process graph.** The `∥ rooms` chip sat across the stacked cards, its glyph rendered as a clipped bar and long item expressions overflowed the pill; and the iterations pill (`1/2`) covered the caption above the card (`INLINE · 3 STEPS`). The chip now sits under the stack, sized for its text, with the glyph drawn at a readable size, and the pill is right-aligned clear of the caption.
- **Workshop:** the note about a *"No tienes permiso para esta acción"* toast now says what it is — a Mateu client cache left in the browser by another application served earlier on the same `localhost` port, replayed against this one (403 *Forbidden* for a UI class this app does not have) — and how to clear it. It is not caused by `allow-anonymous`.
- **Only one `workflows/` directory was read from the classpath.** Definitions were loaded with `classpath:/workflows/…`, which Spring resolves against the first root that has the directory: in an app with both `src/main/resources/workflows` and `src/test/resources/workflows`, the test one hid every definition of the main one — in tests and under the workflow-test kit — and a stale `target/test-classes/workflows` kept hiding them until `mvn clean`. Both classpath loaders (the memory repository and the JPA importer) now read the `workflows/` directory of every classpath root (`ClasspathDefinitionFiles`). **When the same id is in more than one root, the first on the classpath wins** — the JVM's class-resolution order, which puts test output before main output and both before dependency jars — and a shadowed copy with different content is logged as a warning naming both files.
- **An identical definition imported from Git after the classpath import recorded a new version** (v1 → v2 with the same content). The classpath import stamps each step with the definition's id and the directory / Git import does not, and the content hash serialized the steps as given. The hash is now normalized (steps stamped with the definition's id, as the stored row has them), so unchanged content records nothing whatever its source; a head recorded by an older engine still matches its unchanged content, so upgrading mints no versions either.
- **LLM_CALL `base-url` and `/v1`.** The `openai` provider (Spring AI 2 over the OpenAI Java SDK) appends `chat/completions` to `base-url` as given, so it must include `/v1` — the documented `base-url: http://vllm.internal:8000` called `/chat/completions` and got a 404 from vLLM/Ollama. The `anthropic` provider is the opposite (the SDK appends `/v1/messages`, so `…/v1` called `/v1/v1/messages`). Both forms are now tolerated: for `openai` a bare host gets `/v1` and a pasted `…/chat/completions` endpoint is cut back to its root; for `anthropic` a trailing `/v1` is dropped.

### Documentation
- `base-url` semantics per provider (with or without `/v1`) in [LLM Calls](doc/src/content/docs/guides/llm-calls.md#base-url-and-v1), the configuration reference and the property's javadoc; the multi-root rule for `classpath:/workflows/` and content-based versioning in Workflow definitions, Testing workflows and the workshop's testing module.

## [2.40.0] - 2026-11-13

### Fixed
- **`forms-engine` in an embedded application stopped it from starting** (*"HumanTaskEvents required a bean of type StreamBridge"*), in a `@WorkflowEmbeddedApplication` and under the workflow-test kit (`@EventConductorTest`) alike: embedded mode switches Spring Cloud Stream off (`EmbeddedModeAutoConfigurationExcluder` excludes its `FunctionConfiguration`), and the forms engine published through a `StreamBridge`. And had it started, the USER_TASK went to the application's `EmbeddedTaskExecutor`, not to the forms engine. Now, next to an embedded engine, the forms engine works in process: it takes every USER_TASK with a `formId` (and its escalations and cancellations) before the executor, the submitted form completes the step on the engine directly, and `HumanTaskChanged` events are Spring application events. Kafka mode is unchanged. `forms.embedded.serve-user-tasks=false` leaves USER_TASKs to the executor; the test kit sets it, so `completeUserTask` keeps working. New SPI in `shared`: `InProcessTaskRoute`, `InProcessUpstream`.
- **`forms.directory-import.*` and `forms.git-import.*` were ignored when the workflow engine was in the same application** (embedded, or `orchestrator-standalone-app`): both engines had an `io.mateu.workflow.infra.config.DirectoryImportProperties` / `GitImportProperties`, only one of each was loaded, and it bound `workflow.*`. The forms engine's are now `FormsDirectoryImportProperties` / `FormsGitImportProperties`.
- **Workshop:** `examples/workshop-hotel-booking` has the forms engine back; module 6 approves through the `booking-approval` form (`scripts/approve.sh`), with the console's **Complete step** as the operator's alternative.
- **Templates inside an inline PROCESS body under a `forEach` lost the item and the business key.** Each child got the item (`as`) and index (`indexAs`) as variables, but as JSON text, so `${room.number}` rendered empty in the body's `HTTP_CALL`s and compensations; and `${businessKey}` rendered the child's generated key (`parent:<id>`), so `Idempotency-Key: "${businessKey}-${room.number}"` — the example of the docs and the workshop — gave neither a stable nor a per-room key. Now a child started for one forEach item (inline or named) reads the iteration's variables as structure in its templates and guards, as an iteration of any other step does; and inside an inline body `${businessKey}` is the business key of the process that owns the body (outermost, for nested bodies). The child keeps its own key as `process.businessKey`, in the console and for everything else, and a named child still reads its own key. What a child inherits is stored with it (migration V62: `inherited_business_key`, `structured_variables`), so it holds in memory, JPA and Kafka modes alike.

## [2.39.0] - 2026-11-13

### Added
- **Edit inline PROCESS bodies in the graph editor.** Double-click an inline PROCESS (or **Edit ▸** in its panel) and its body becomes the graph being edited, with every tool — palette, links, panel, delete; a breadcrumb shows the path and **Esc** / **↩ Back** returns to the level above, at the arrangement and zoom it was left. Bodies nest. Edits are written back into the step's `steps`, so the host still receives the whole definition. A PROCESS panel switches between naming a child (`childWorkflowDefinitionId`) and writing it in line (a fresh body is a START and an END; the side switched away from is kept for the session).
- **Panel fields for the new flags:** `forEach.onIterationFailure` and `forEach.label`, **Compensate losers** on an XOR join and **Compensate abandoned** on an END — each with the message `eventconductor:validate` would give when the combination is refused. The Mateu step form shows `compensateLosers` only on an XOR join.
- **VS Code execution view: double-click opens child runs.** The view links the child processes on its current page into the graph, so a double-click on a PROCESS node, an iteration card or a lane header (`ec-open-process`) navigates to that run.

- **A forEach opens into its iterations on the process graph.** In a process view, double-click a forEach node: it expands into one card per iteration (item index, coloured by state, the error and attempt on hover), fanning out of the same incoming and outgoing edges; double-click again to collapse. Up to 20 cards are drawn, the rest as "+N more"; the overlay lists up to 100 (`iterations.items`, also on `GET /workflow/api/processes/{id}/graph`).
- **Double-click a PROCESS node to open its child run.** The graph fires `ec-open-process` with `{processId, stepId, itemIndex?}`, and the admin console navigates to that process; in an expanded forEach over PROCESS, each iteration opens its own child. The definition editor and the definition view are unchanged.
- **Inline PROCESS bodies open into lanes on the graph.** Double-click a PROCESS step written in line (`steps:`): in a process view it opens into one lane per run — per forEach iteration, headed by its `forEach.label` ("Hab. 101") and state, or the one child run — with the body's steps inside coloured by how they stand in that run; double-click a lane's header to open its child process. In a read-only definition view the body opens once, as declared. Up to 20 lanes are drawn, the rest as "+N more"; the body states of those child runs are read in one batched query (`StepExecutionRepository.findByProcessIds`). Expanded forEach iteration cards show the iteration's label too. In the editor the node reads `⚙ inline · N steps`.
- **Inline PROCESS bodies.** A PROCESS step can write its child workflow in line, under `steps:`, instead of naming one with `childWorkflowDefinitionId` (exactly one of the two). It runs exactly as a named child — with a `forEach`, one child process per item: a dynamic fork whose branches are written where they are used. The body becomes the definition `<workflow>.<step>`, built from the parent's snapshot when a child starts: versioned with the parent, inheriting its sensitive variables, required scopes/roles and tags, and impossible to start on its own. It is validated as a workflow of its own, at load and by `eventconductor:validate`, with its problems located (`booking.rooms: …`).
- **`forEach.onIterationFailure`**: `failFast` (the default, as before), `continue` (the other iterations run on and the step completes, `output` elements becoming `{status, value | error}`) or `compensateAll` (all run, then any failure fails the step and compensates every completed iteration; needs `completion: all`). A `completion` condition can read `failedIterations`.
- **`forEach.label`**: a JEXL expression, evaluated once per iteration over its item, that names it — `reserve · Hab. 101` in the Steps tab instead of `item 2`, and `itemLabel` in the REST and MCP step views (migration V60). A label that fails to evaluate leaves the iteration unnamed; it never fails it.
- **`compensateLosers: true` on an `XOR` join** abandons the branches it does not go on with: their waiting or running steps are cancelled and their completed compensable steps compensated, newest first. Without it the other branches run on, as before.
- **`compensateAbandoned: true` on an `END`** also compensates what the branches it cuts short completed in time.
- Both are *cleanup* compensations: they do not move the process status or trigger a rollback, and one that fails is an incident in the Errors tab, not a failure of the process. Validated by the engine and `eventconductor:validate` (`compensateLosers` only on an `XOR` join, `compensateAbandoned` only on an `END`); absent or `false` they are left out of the JSON, so existing definitions keep their version hash.

### Fixed
- **Memory mode: a worker answering inline inside a fan-out could leave a sibling branch open in a completed process.** In memory mode a save acts on its events at once, so an embedded worker that answers on the dispatching thread drove the process on in the middle of the step-over that started it. When that branch ran to END — an `XOR` winner, a `CHOICE` routing to END — the END cancelled the sibling branch the FORK had not saved yet, and the step-over then saved its own stale copy of that branch over the cancellation: it stayed `PENDING` in a `COMPLETED` process. A step-over's writes now all land before any of their consequences run, the ordering the outbox already gives JPA mode (`DeferredEvents`). JPA and Kafka modes are unchanged.
- **Dark theme:** the forEach/repeat/loop/timeout chips no longer glare as pastel pills, and the step panel's text follows the theme in hosts that do not set a body colour (IDE webviews).
- **A forEach iteration whose work finished after the engine cancelled it was never compensated.** When a forEach failed fast (or stopped because the process failed), the iterations still at a worker, or running a child process, were cancelled. But cancelling races with the work: a worker that had already made the booking, or a child process that had already completed, reported COMPLETED after the cancellation, and that report was dropped as stale. The iteration stayed CANCELLED, the saga never undid it, and the booking was left behind in the target system.
  - That late COMPLETED is now kept as a completed run, with what it reported, when its step declares a compensation. Late answers for steps without a compensation are still ignored.
  - The rollback undoes it whenever it lands. Before the rollback reaches its step, it is included as usual. While that step's compensation is running, it waits for that run and then gets a new one. After the process was already `COMPENSATED`, the process goes back to `ERROR`, runs a new pass of the compensation over just that iteration, and ends `COMPENSATED` again.
  - A compensation container now records the iterations it undoes (`units` in its scope), so a later run covers only what is still to undo. A run started by an earlier engine counts as covering every iteration that had completed when it started.
- **A step on a parallel branch whose work finished after the engine cancelled it was never compensated either.** The same race outside a forEach: the rollback, once done, cancels what is still running on the other branches, and an `END` cancels the branches it cuts short. A worker that had already booked, or a child process that had already completed, reported `COMPLETED` afterwards and the report was dropped.
  - That late `COMPLETED` is now kept (with what it reported, on the run) when the step declares a compensation, and undone: by the rollback in a failed process (a new pass if it had already finished), and by a *cleanup* compensation in one that completed. Late answers for steps without a compensation, or for a process an operator cancelled, are still ignored.

- **A child process the engine cut short was cancelled, not undone.** When a `PROCESS` step's child was still running and the engine cancelled the step — the parent rolling back, a `forEach` over `PROCESS` failing fast, an `XOR` join with `compensateLosers` or an `END` with `compensateAbandoned` abandoning the branch — the child was only cancelled (or, during a rollback, left running until the rollback ended). Whatever it had already done (a room held, not yet confirmed) stayed in the target system.
  - Such a child is now **rolled back**: its in-flight work is cancelled, its completed compensable steps are compensated newest first (including steps that complete after being cancelled), and it ends `COMPENSATED` — or `COMPENSATION_FAILED` — also when it had nothing to undo. Its own running children follow, recursively.
  - The parent's rollback **waits** for those children: it ends `COMPENSATED` once they have, `COMPENSATION_FAILED` if one could not finish undoing. A rolling-back parent now stops a running child as soon as its rollback starts, rather than at its end.
  - Undone once: a child still running undoes its own steps (the parent's `PROCESS` step stays `CANCELLED`, so its `compensationStepId` does not run); a child that already completed is undone by that `compensationStepId`, and left alone.
  - Unchanged: an operator's cancel (console, REST, MCP) cancels the children without rolling anything back; an `END` without `compensateAbandoned`, a `forEach` completing early, or a parent that failed with nothing to compensate cancel the child as before.
  - The process records why it was rolled back from outside (`rollbackReason`, migration V61).

## [2.38.1] - 2026-11-09

The Docker images of 2.38.0 were never published: the release's image scan stopped them. Use this version.

### Security
- **`snappy-java` 1.1.10.9**, for CVE-2026-108106 and CVE-2026-93451 (high, denial of service on malformed compressed input). It arrives through `kafka-clients`.
- **`guava` 33.7.2** in the rules app, for CVE-2026-102554 (high).

## [2.38.0] - 2026-11-08

Debounce gets a ceiling, what happened to one flow-control key can be looked up, and Mateu moves to 3.0-beta.52.

### Added
- **`startPolicy.maxWait`.** A ceiling on a debounce: however often a key keeps changing, its start waits at most this long after the first one. Equal to `debounce`, the window is fixed and counted from the first start.
- **Following a flow-control key.** Receipts record the rendered key: `GET /workflow/api/events/received?flowKey=`, `listReceivedEvents` and a filter on **Received events** list what happened to one key (migration V59).
- **What a debounce folded, on the process.** A process started by a debounce gets `flowControlFoldedStarts` and `flowControlFirstStartAt`.

### Fixed
- **A flow-control key that could not be released stopped every other key's release**, since the pass stopped at the first failure and always began with the oldest.
- **With `memory` persistence, a failed release lost the waiting start.** The store now undoes a failed key as the database does.

### Changed
- **Mateu 3.0-beta.52**, on the engine, apps and testbenches (from 3.0-alpha.411). `demo/shell` stays on 3.0-beta.51, since its sign-in uses `@KeycloakSecured`, which beta.52 removes. (#613)
- **The Forms and Rules consoles no longer redirect the browser to a Keycloak host of their own.** Their `@KeycloakSecured` named a host that was not the deployment's and is gone with the annotation. Access is enforced by each app's `SecurityConfig`, or by whatever sits in front of it. (#613)

### Documentation
- The flow-control guide said a crash could lose a start. With `jpa` and a broker it cannot: it stays waiting, or is sent twice and collapses. It also gains a recipe for keeping an entity's changes without losing any.

## [2.37.0] - 2026-10-26

A gauge of the open incidents, so an integration can be watched and alerted on from a dashboard.

### Added
- **`eventconductor.incidents.open` gauge.** How many processes are stopped on an incident right now, per definition — the backlog of the incidents view, for dashboards and alerts.
  - `eventconductor.process.errored` only counts failures as they happen.
  - Counted every `workflow.incidents.gauge-interval-ms` (60 s by default; `0` turns it off).
  - The observability reference now suggests four alerts for an event-driven integration. (#588)

## [2.36.0] - 2026-10-24

The graph editor's Step Properties panel now covers every property of a step.

### Added
- **Graph editor: the Step Properties panel covers every step property.**
  - Editable where a property is a scalar or a list, and a read-only summary ("Edit … in the YAML") where it is a structured block.
  - A new Advanced section holds the run cap, the required scopes and roles, and any deprecated fields a definition still carries.
  - Topic can be set on every step dispatched to a worker, PUBLISH_EVENT included.
  - Node captions describe every step type. (#484)
- **Graph editor: USER_TASK assignment and escalation, and sensitive outputs.**
  - A USER_TASK's assignee, candidate users and groups, priority, due and follow-up dates can be edited in the panel; each value may be a `${...}` template.
  - Its escalation shows as a read-only summary.
  - Any step that writes variables can declare `outputVariables` and mark them `sensitiveOutputs` under Advanced. (#585)

## [2.35.0] - 2026-10-24

The orchestration core no longer performs actions. HTTP_CALL, LLM_CALL and now PUBLISH_EVENT are tasks served by built-in workers, and those workers ship inside the orchestrator: a definition that calls an API, asks a model or publishes an event needs no worker deployment.

### Upgrading
- **Applications with a hand-written `EmbeddedTaskExecutor`** (instead of `worker-embedded`) must now serve `publish-event@1` too, for example by adding `worker-events` and dispatching through the worker SDK. Otherwise their PUBLISH_EVENT steps stay PENDING. Applications that run `worker-embedded`, or the test kit, need nothing: `worker-embedded` brings `worker-events`. (#582)
- **Kafka deployments that already run `http-worker-standalone-app` / `llm-worker-standalone-app`**: with the Helm chart, nothing to do, because an enabled `httpWorker` / `llmWorker` takes its topic out of the orchestrator's. Elsewhere, keep only one consumer per topic. Either remove the topic from the orchestrator's `BUILTIN_WORKER_TOPICS` and set `workflow.http.enabled=false` / `workflow.llm.enabled=false` on it, or retire the standalone worker. To move a topic onto the orchestrator, roll out once with `BUILTIN_WORKERS_START_OFFSET=latest`, or the tasks still retained on the topic run again. (#582)
- New topic **`event-publications`**: auto-created where `auto-create-topics` is on, otherwise provision it. (#582)

### Added
- **`worker-events`** module, with the built-in `publish-event@1` task behind PUBLISH_EVENT steps. In Kafka mode it sends the CloudEvent to the destination's topic (`workflow.events.destinations`). In embedded mode it hands the event to the application's `ExternalEventPublisher`, then the loopback. `workflow.events.worker.enabled` / `.topic` (default `event-publications`). (#582)
- **Built-in workers in the orchestrator image**: `orchestrator-standalone-app` serves `http-calls`, `llm-calls` and `event-publications` itself (consumer group `orchestrator-builtin-workers`, `BUILTIN_WORKER_TOPICS`, `BUILTIN_WORKERS_START_OFFSET`), configured under `workflow.http.*` / `workflow.llm.*` like the standalone workers. Helm: `orchestrator.builtinWorkers.{httpAllowedHosts, existingSecret, startOffset}`. (#582)
- **`builtin-workers`** (pom): `worker-embedded` + `worker-events` + `worker-http` + `worker-llm`, one dependency next to an embedded engine. (#582)

### Changed
- **PUBLISH_EVENT is a task.** The engine still renders and validates the event when the step starts; a bad destination or template still fails the step at once. It now dispatches `publish-event@1` through the outbox, and the worker sends the event and completes the step. Delivery stays at-least-once, with the same stable `ce_id`. The step now completes after the send, with the retries, timeouts and incidents of any worker step, and `workflow.default-step-timeout-ms` applies to it. USER_TASK escalation events are still relayed by the engine. (#582)
- `http-worker-standalone-app` and `llm-worker-standalone-app` are optional: use them to keep egress and its secrets out of the orchestrator's pods. `apps/docker-compose.yml` no longer starts an `http-worker`. (#582)
- `__event`, the rendered event a publish-event task carries, is sealed like `__http` / `__llm` / `__agent` when the process has sensitive variables. The worker sends the event with the task's W3C trace headers, as the relay did. (#582)
- `eventconductor:check-migration`: a PUBLISH_EVENT step is no longer counted as instantaneous. A process can wait in it, so a step without a counterpart in the target is an error, not a warning. (#582)
- The engine reads every built-in step type's task id and default topic from one registry (`BuiltInTasks`) instead of branching per type. (#581)
- `worker-kafka`'s `consumeWorkerEvent` backs off for an application's own bean of that name. (#582)

## [2.34.0] - 2026-10-20

The agent step is now `AGENT`: agents published and governed in the IA catalogue, run by the durable IA runtime (contributed by @alejbormeg in #555). The inline `AGENT_CALL` step from 2.32.0 is removed.

### Breaking
- **`AGENT_CALL` removed** (added in 2.32.0). Use the `AGENT` step instead: agents are published in the IA
  catalogue and run by the IA runtime. A definition that still declares `type: AGENT_CALL` fails to load — in the
  engine and in the Maven plugin — with "AGENT_CALL was removed in 2.34.0; use the AGENT step (agents from the IA
  catalogue)". Gone with it: the `agent` step block, the built-in `agent-turn@1` task (worker-llm), the test kit's
  `whenAgent(...)`, the MCP tool `getAgentTranscript`, the `agent` field of a step execution in the REST/MCP API and
  the console's Agent tab. (#568)
- A process started before the upgrade that reaches an `AGENT_CALL` step, or has one running, fails that step,
  final, with error code `STEP_TYPE_REMOVED`; migrate it to a version that replaces the step, then retry. (#568)

### Upgrading
- V57 adds nullable columns only (rolling-upgrade safe). Deploy the engine and the IA agent runtime together; configure `workflow.agents.*` before importing definitions with AGENT steps. (#555)

### Added
- **`AGENT` step** — invoke an agent published in the IA catalogue (`agent: {ref, taskPrompt, input, outputVariable, mcp?, rag?, peers?}`); references and capability selections checked against the catalogue at import (`workflow.agents.catalogue-url`, `token-uri`, `client-id`, `client-secret` / `WORKFLOW_AGENTS_*`, client credentials), in JPA and memory mode. Dispatched as `run-agent@1` on `agent-calls`; durable invocations (V57); `REVIEW_REQUIRED` holds the process until the runtime's correlated reconciliation; a timed-out or cancelled invocation is held until the runtime confirms it stopped. Works with `forEach` (one invocation per item). Guide: [Agents in workflows](/guides/workflow-agents/). (#555)
- An AGENT step receives sensitive variables only with `agent.allowSensitiveVariables: true` (engine and Maven plugin); `__agent` is sealed like `__http`/`__llm`. (#555)
- Test kit: `runtime.whenAgent(step).thenOutput(json)` / `.thenReviewRequired()` / `.thenFail(code, message)` / `.thenCancelled()` / `.thenNoReply()`, `runtime.resolveAgentReview(process, step)`; the kit's catalogue never contacts the IA catalogue. (#555)
- Processes REST API: `StepExecution.agent` (`invocationId`, `underReview`, `holdReason`, `lastStateSequence`); MCP `getProcessDetails` shows the invocation and hold reason. (#555)
- Graph editor: published-agent picker; VS Code **EventConductor: Configure Agent Catalogue** (endpoint + SecretStorage credentials). (#555)

### Changed
- Instance operations: while an AGENT invocation is under review, complete-step, retry-from-step, migration, resume, retry and restart are refused (`409`); an invocation in flight is not completed, reset, migrated or restarted by hand. Setting variables stays allowed. (#555)
- `TaskExecutionRequested.invocationId`, `TaskStatusChanged.invocationId`/`reviewResolved`/`stateSequence`, `TaskCancellationRequested.invocationId`, `StepExecutionStatusChanged.invocationId` appended (null and left off the wire for every other step). Record patterns over these DTOs stop compiling: use type patterns. The embedded worker SDK echoes the invocation. (#555)
- HTTP workers with `workflow.workers.http.topics=*` leave `agent-calls` to the agent runtime. (#555)
- New `json:` template/guard namespace: `json:parse(text)`. (#555)

## [2.33.1] - 2026-10-20

A patch release: upgrade every kafka-mode deployment. Under concurrent writes to one process (e.g. a parallel `forEach`), versions up to 2.33.0 could discard whole batches of engine events and leave processes stuck forever. No migrations.

### Fixed
- **Critical — kafka mode lost events under contention, leaving processes stuck forever** (all released
  versions up to and including 2.33.0). A retryable failure in an engine consumer (an optimistic-lock
  conflict or deadlock between the outbox and upstream consumers writing the same process — constant
  under a parallel `forEach`) was retried 9 times with no back-off by Spring Kafka's default batch error
  handler and then discarded; 12–19% of fan-out processes never finished. Every engine consumer now
  redelivers retryable failures from the failed record with exponential back-off and no limit
  (`workflow.consumer.retry.*`), parks only non-retryable records on `dead-letter`, and counts
  redeliveries in `eventconductor.events.redelivered`. (#565)
- **Task replies refused by the broker were discarded after 3 attempts** (worker-kafka, standalone/HTTP/LLM
  workers, rule runtime; all released versions): the task's offset was committed unanswered and its
  process waited forever. Task consumers now redeliver until the reply is accepted
  (`eventconductor.worker.consumer.retry.*`, `eventconductor.worker.tasks.redelivered`). (#565)
- The process-index projector no longer discards a batch it failed to write (`projector.consumer.retry.*`). (#565)
- A dead letter the broker refused was silently lost; it now fails the record so it is redelivered. (#565)
- memory persistence no longer slows down as history accumulates: step executions are indexed by process, processes by business key and invocations by process (throughput had fallen ~20× across five batches of 4,000 processes). (#563)
- memory persistence: synchronous invocations with different idempotency keys no longer run one at a time. (#563)
- embedded/JPA: the outbox relay thread stops when the engine's context closes instead of polling a closed connection pool forever. (#563)

### Added
- `scripts/benchmark.sh`: a reproducible local benchmark (six scenarios × embedded/memory, embedded/JPA, kafka 1 and 2 pods, Testcontainers PostgreSQL + Redpanda) writing JSON + Markdown; results published in *Reference → Benchmarks (local)*. (#563)
- `AiReferenceExamplesTest` (workflow-maven-plugin) and `AiReferenceExamplesEngineTest` (workflow-engine): every JSON/YAML example in the skills and AI reference files is validated against the schemas and the engine's rules on every build. (#566)

### Docs
- **AI material for 2.33** (#566): the Claude Code skills (`eventconductor`, `eventconductor-scaffold`, `eventconductor-run`) and `doc/public/eventconductor-ai-{compact,full}.md` / `llms.txt` cover everything since 2.26 — secure defaults, request/response and `awaitReply`, loops, test kit, operations, incidents, search and batch operations, HTTP workers, migration, human-task assignment, `AGENT_CALL`, sensitive variables, updates, flow control, `CONTINUE_AS_NEW`, Kafka redelivery — with a decision guide, twelve validated patterns, validation errors and upgrade notes 2.27 → 2.33.
- Embedded `HTTP_CALL`/`LLM_CALL` need `worker-embedded` beside `worker-http`/`worker-llm` (http-calls, llm-calls guides); maven-plugin version; workers guide fixes. (#566)

## [2.33.0] - 2026-10-19

### Upgrading
- **Migrations V55, V56 and V56.1** run on start: `process_update` and `workflow_definition_entity.updates_json` (V55); flow-control tables and nullable columns, including `process_entity.released_business_key` (V56); and two indexes on existing tables, built `CONCURRENTLY` on PostgreSQL (V56.1, a non-transactional Java migration). V56 takes a brief exclusive lock per `ALTER TABLE` without rewriting the table; on a busy database set a `lock_timeout` or upgrade off-peak.
- **Flyway lock:** the engine's migration runner now takes a session-level lock on PostgreSQL so concurrent index builds can run; other Flyway setups fall back to an ordinary index build after 30 s.
- **Rolling upgrade:** `process_entity.business_key` stays UNIQUE, so 2.32 pods keep rejecting duplicates during the rollout. Don't import definitions that use `CONTINUE_AS_NEW` or a reusing `businessKeyPolicy` until every pod runs 2.33; a 2.32 console shows an empty business key for runs that handed theirs on.
- **`TaskExecutionRequested` gained a `priority` field.** Code that deconstructs it with a record pattern must add the field (JSON workers are unaffected).

### Added
- Process updates: a definition declares named `updates` (JSON Schema `accepts`, `acceptedWhile`, `validate` guards, `set`, `completes`, `reply`/`replyTemplate`, `sensitive`) — validated writes to a running process that answer with a result, any number of times, applied under the process lock by its owner. `POST /workflow/api/processes/{id}/updates/{name}` (and by business key) with `Idempotency-Key` and `Prefer: wait=N` (200 / 202 + Location / 400 / 404 / 409 / 422 / 500), `GET /workflow/api/updates/{id}`, `GET /workflow/api/processes/{id}/updates`; Kafka `process-update-requested`; MCP `updateProcess`, `listProcessUpdates`. (#560)
- Update-with-start: `POST /workflow/api/definitions/{id}/update-with-start` starts the process when its business key is free (the update is its first act) or updates it; pluggable `UpdateWithStartPolicy`; MCP `updateWithStart`. (#560)
- `process_update` table (V55) and `workflow_definition_entity.updates_json`; Updates tab on the process detail; metric `eventconductor.process.updates`. (#560)
- Test kit: `runtime.update(...)`, `runtime.updateWithStart(...)`, `UpdateOutcome` and its assertions, `hasAppliedUpdates(...)`. (#560)
- **Updates and sensitive variables** (#560): idempotency uses the keyed fingerprint; payload fields written into sensitive variables (or marked `sensitive`) are stored and sent encrypted; results of updates that read sensitive variables need `allowSensitiveVariables: true`, are stored encrypted and are returned in clear only to the request that sent them (and its retries).
- **Flow control** — `startPolicy` with `debounce`, `throttle` (`onLimit: queue|drop`) and `singleton` (`skip|replace`) per rendered key, on event triggers (definition, events.yaml, UI/REST/MCP) and on the definition (REST starts, sync invocation). Durable (V56), safe across pods, receipts and metrics (`eventconductor.flow.starts`). (#561)
- **Worker rate limits** — `workflow.workers.rate-limits.<topic>.{permits,period}` for Kafka, HTTP and embedded dispatch; tasks over the limit wait PENDING without their timeout running, released by priority and fairly across processes (`eventconductor.dispatch.rate_limited`). (#561)
- **Task priority** — `priority: 0–100` on worker steps, honoured by the HTTP worker queue, the embedded pool and the rate-limit queue. (#561)
- **CONTINUE_AS_NEW** step — a fresh run with the same business key and mapped variables, linked to the previous (`continuedFrom`/`continuedAs`, outcome `continued`). (#561)
- **`businessKeyPolicy`** — `unique` (default), `allowAfterFinished`, `allowAfterFailed`, `terminateRunning`. `process_entity.business_key` stays UNIQUE (the current holder); a run that hands its key over keeps it in `released_business_key` (V56). Rolling upgrades from 2.32 are safe; V56.1 builds its indexes CONCURRENTLY on PostgreSQL. (#561)
- REST `POST /workflow/api/processes` may answer 202 (held back) and 429 (dropped); sync invocation refusals `SINGLETON_RUNNING` and `THROTTLED`; MCP `listRunsOfBusinessKey`; receipt outcomes `DEBOUNCED`, `THROTTLED`, `DROPPED`, `SKIPPED`, `REPLACED`. (#561)
- **Update-with-start follows `businessKeyPolicy`** (#561): a running holder receives the update; an ended one either refuses it (`unique`) or a new run starts with the update applied first.

### Security
- Flow-control keys (`startPolicy.key`) and business keys computed from a sensitive variable are refused at definition load, in the engine and the Maven plugin (#561).

### Fixed
- The in-memory process store refuses a second holder of a business key, like the database's UNIQUE constraint; before, a lookup by key could return either of two holders (#561).

## [2.32.0] - 2026-10-19

### Upgrading
- **Migration V53** runs on start: `workflow_definition_entity.sensitive_variables_json`, and `request_hash` of sync invocations widened to 255.
- **Sensitive variables need keys:** a definition declaring `sensitiveVariables` is refused without `workflow.encryption.keys.<id>` and `workflow.encryption.active-key`, and an engine whose store already holds encrypted values does not start without them. Nothing changes for definitions that declare none.
- **Workers over Kafka or HTTP** receive sensitive values encrypted unless they are configured with the same keys (`worker-api` decrypts inputs and re-encrypts outputs). Embedded workers get plaintext.

### Added
- **`AGENT_CALL`** (#556): a language model works towards a `goal` with an allowlist of tools (`step`, `http`, `process`, `task`), each with an `inputSchema` and an optional human `approval`. Every model turn and every tool call is a step execution with its own retries, timeouts, compensation and audit; the conversation is rebuilt from the stored executions, so it survives restarts. Bounded by `maxSteps`, `maxTokens` and `maxDuration`; answer mapped through `output`. Agent tab and diagram in the console. Built-in task `agent-turn@1` in `worker-llm` (Anthropic, OpenAI-compatible).
- **Test kit:** `whenAgent(stepId)` scripts an agent's model turns (`thenCallTool`, `thenCallTools`, `thenAnswer`, `thenFail`, `costing`) — real providers are never called (#556).
- **Sensitive variables** (#557): `sensitiveVariables: [cardNumber, "patient.*"]` on a definition and `sensitiveOutputs: true` on a step. Values are sealed with AES-256-GCM (`ec:enc:v1:<keyId>:…`, key rotation: encrypt with the active key, decrypt with any configured one; an `EncryptionKeySource` SPI for KMS/Vault) in process and step variables, sync replies, forEach data, the outbox, Kafka, the HTTP task queue, forms rows, batch parameters, rendered HTTP/LLM requests and migration mappings.
- **Masking and audited reveal** (#557): sensitive values show as `••••` in the console, REST and MCP; revealing one needs a role in `workflow.security.sensitive.reveal-roles` and a reason (`POST /workflow/api/processes/{id}/variables/{name}/reveal`, MCP `revealProcessVariable`), and every reveal or refusal is audited. Process logs and agent transcripts are scrubbed.
- **Opt-ins for model steps** (#557): `LLM_CALL` (`llm.allowSensitiveVariables`) and `AGENT_CALL` (`agent.allowSensitiveVariables`) are refused when they read a sensitive variable unless they opt in.

### Changed
- **Sync invocation fingerprints** are HMAC-SHA256 with a key derived from the active encryption key when keys are configured (`h1:<keyId>:…`), so a request's fingerprint cannot be brute-forced back to its sensitive values (#557).
- **Instance migration** follows the target version's declaration: values that become sensitive are encrypted in place (history included), values that stop being sensitive are stored in clear from then on; dry run and `check-migration` warn without showing values (#557).
- The INFO "Processing domain event" lines and the forms consumer log no longer print variable values (#557).

### Security
- Search attributes, correlation keys and lock keys computed from a sensitive variable are refused at definition load (engine and Maven plugin) (#557).

## [2.31.0] - 2026-10-19

### Upgrading
- **Forms engine migration V8** runs on start (the forms engine's own Flyway sequence): assignment columns and candidate tables. The workflow engine adds no migration.
- **Rolling upgrade with escalations:** upgrade forms engines and workers before any definition uses `escalation` — consumers older than 2.31 do not know the `human-task-escalation-requested` message on `downstream` (#553).
- **Claimed tasks are `ASSIGNED`** (they stayed `PENDING` with a holder), and a cancellation no longer rewrites an already-completed task to `CANCELLED` (#553). Inbox filters or reports that read task status should account for `ASSIGNED`.

### Added
- Migrate running processes to another version of their definition: `MigrateProcessUseCase` with a step mapping, variable mapping and dry run; tasks in flight kept or re-dispatched, timers and message waits re-armed, forEach/loops moved; refused while a saga rolls back. (#551)
- `POST /workflow/api/processes/{id}/migrate` and `/migrate/dry-run`; MCP `migrateProcess`, `dryRunProcessMigration`, `migrateProcessesInBatch`; Kafka `migrate-process-requested`; domain event `process-migrated`. (#551)
- Batch operation type `MIGRATE` (`targetVersion`, `fromVersion`, step mapping, variables). (#551)
- Console: process "Migrate…" with preview, definition "Migrate instances…". (#551)
- Maven goal `eventconductor:check-migration` (from a git ref or path) for CI. (#551)
- Guide "Migrating running processes". (#551)
- **USER_TASK assignment** — `assignment: {assignee, candidateUsers, candidateGroups, priority, dueDate, followUpDate}`, templates rendered from the process (forEach item included) at task creation; a task that names people is visible/claimable only by them, their groups and task admins (`forms.tasks.admin-roles`). (#553)
- **USER_TASK escalation** — `escalation: [{after, action: reassign|notify|escalateTo, to, escalateTo, publishEvent}]`, timer-driven on the deadline scan (test kit `advanceTime` skips to them), once each, audited on the timeline; `escalateTo` routes like `onTimeoutStepId`. Metric `eventconductor.tasks.escalations`. (#553)
- **Task inbox** — filters mine / claimable / my groups / overdue / priority / process / business key, sort by priority or due date, overdue and escalated badges in the forms UI; new REST API `/forms/api/tasks` (list, get, claim, release, complete, assign) and MCP tool `searchTasks`. (#553)
- **Task lifecycle events** — `created/assigned/claimed/released/completed/cancelled/escalated` published as CloudEvents (`io.eventconductor.task.*`) on `human-tasks`, counted as `eventconductor.tasks.events`; usable by event triggers for notifications. (#553)
- **Forms schema V8** — assignment columns and candidate tables (forms engine's own Flyway sequence). (#553)

### Fixed
- **Migration without JPA:** the migration planner reads definition history through a port, so apps without JPA on the classpath (the test kit, memory mode) start (#551).

### Security
- **Docs build:** `postcss-selector-parser` overridden to 7.1.6 (GHSA-rj75-hqrm-r3gf, Dependabot alert 73); build-time only (#554).

## [2.30.0] - 2026-10-19

### Upgrading
- **Migrations V48, V49 and V50** run on start (Flyway): `process_search_attribute` (V48), `batch_operation` (V49) and `http_task` (V50). New tables only; nothing is backfilled.
- **Incidents' "Retry all" runs as a batch operation**: it answers at once with the batch id and retries in the background (#547).

### Added
- **Operate running processes** (#545): set the variables of a live process, complete a step by hand, and run a process again from one of its steps (downstream steps reopened, JOIN/CHOICE aware, step-level and process locks re-taken). Each operation runs under the process lock, is refused on finished processes and during a rollback, and understands forEach iterations and loop passes (only current executions are operated on). From the process detail in the admin UI, `POST /workflow/api/processes/{id}/variables`, `/steps/{stepExecutionId}/complete`, `/retry-from/{stepId}`, MCP tools, and Kafka upstream commands `set-process-variables-requested`, `complete-step-manually-requested`, `retry-from-step-requested`.
- **Audit of manual operations** (#545): who, when, what and why in the process log (`operator:<subject>`), an Operations tab on the process detail, the `eventconductor.processes.operations{operation}` counter, and `workflow.security.operations.required-roles` for every manual operation.
- **Incidents** (#545): failed steps grouped by definition, step and error family — an Incidents page with drill-down, `GET /workflow/api/incidents`, `GET /{key}/processes` and `POST /{key}/retry`, MCP `listIncidents`, `getIncidentProcesses` and `retryIncident`; "Retry all" starts a RETRY batch over the group (#547). A failed forEach counts as one incident.
- **Search attributes** (#547): `searchAttributes: {customerId: "${customerId}", amount: {value: "${total}", type: number}}` (keyword, text, number, date, bool; at most 20) on a definition, evaluated per process whenever it is saved and stored in `process_search_attribute` and the process index. Filter by them on the Processes page, in `GET /workflow/api/processes` (`attr.<name>=`, `.gt/.gte/.lt/.lte`, `query=customerId = "C-9" AND amount > 100` — parsed and bound, never concatenated) and MCP `listProcesses`. Part of the definition's version hash.
- **Batch operations** (#547): CANCEL, RETRY, RESTART, PAUSE, RESUME, SET_VARIABLES and RETRY_FROM_STEP over every process matching a filter (definition, status, tag, dates, search attributes). A single-node runner (a `SchedulerPass`) pages through matches at a configurable rate, resumes after a restart, can be cancelled, and checks authorization and audits per process (the batch creator is the operator). Batch operations page, "Retry/Cancel all matching" on Processes, `POST/GET /workflow/api/batch-operations`, MCP tools, metrics `eventconductor.batch.*`.
- **Workers over HTTP, in any language** (#544): `/workflow/api/workers` — `activate` (long poll with leases), `tasks/{id}/complete`, `/fail`, `/inject`, `/heartbeat` (extends the lease; answers `cancelled: true` after a cancellation). Tasks for the topics in `workflow.workers.http.topics` are queued in `http_task` and claimed with `SKIP LOCKED`; an expired lease redelivers, a reply for an old attempt is refused (409), and a manual completion, retry-from-step or cancel invalidates the task. Worker API keys in `workflow.workers.http.api-keys` open this API only. Metrics `eventconductor.workers.http.*`.
- **Python worker SDK** (#544): `sdks/python/eventconductor-worker`, standard library only (Python 3.9+): `Worker(url, api_key).task("topic")(handler)`, heartbeats, graceful shutdown, retries with backoff. Not on PyPI yet.

### Changed
- The OpenAPI spec of `/workflow/api/**` now also describes the worker, operations, incidents and batch endpoints.

## [2.29.0] - 2026-10-19

### Upgrading
- **Migration V47** runs on start (Flyway): seven nullable columns on `step_execution_entity` for iterations and loop passes; no backfill.

### Added
- **Loops and multi-instance** in the workflow DSL: `forEach` runs a step once per item of a list (parallel or sequential, `maxConcurrency`, `output` collected in item order, `completion: all | any | <condition>`); `repeat` runs a step again until a condition holds (`until`, `maxIterations`, `delay`); `loopBack` re-runs the section from `to` to a step while `while` holds — an explicit back-edge, so precondition cycles stay an error. Validated at import and by the Maven plugin (shared `LoopRules`). New guide "Loops and Multi-Instance". (#543)
- Graph editor: forEach drawn as stacked cards, repeat/loopBack chips and a back-edge; the properties panel edits the three blocks. Process diagram shows iteration and run counts. (#543)
- Configuration: `workflow.foreach.max-items` (1000), `workflow.loops.max-iterations` (1000). (#543)
- Processes REST API `/steps` and MCP `getProcessDetails` steps carry `iteration`, `superseded`, `parentExecutionId`, `itemIndex`. (#543)
- Processes REST API — `/workflow/api/processes`: start (idempotent on the business key: 201, or 200 with the existing process; 409 for a key of another definition), read (`/{id}`, `/by-key`, `/steps`, `/variables`, `/logs`), list with `definitionId`, `tag`, `status`, `from`/`to`, `businessKey`, `q` and paging, and `cancel`/`pause`/`resume`/`retry`/`restart`/step `retry` (202; 404/409 answered synchronously). Same `X-Api-Key` rule as the rest of `/workflow/api/**`; flow authorization gates start, reads and commands; errors are problem+json. (#527)
- OpenAPI description of `/workflow/api/**`: published at `/openapi/eventconductor-api.yaml` on the docs site (checked against the controllers by the build), and served live as `/v3/api-docs/eventconductor` when the application adds springdoc (optional dependency, 3.1.1) and sets `workflow.api.openapi.enabled=true`. (#527)
- `workflow-test` (test scope): test your own workflow definitions in plain JUnit 5 — `@EventConductorTest`, `WorkflowTestRuntime` with time skipping (`advanceTime` fires TIMERs, timeouts, retry backoffs and cron occurrences in milliseconds), task mocks (`whenTask/whenStep … thenComplete/thenFail/thenAnswer/thenTimeout`), `HTTP_CALL`/`LLM_CALL` stubs, and AssertJ process assertions (`isCompensated`, `hasPassedSteps`, `isWaitingAt`, `hasReplied` …). Guide: Testing Workflows. (#548)
- Engine: `eventconductorClock` bean / `EngineClock` — the single source of business time; every scheduler implements `SchedulerPass.runOnce()`; `workflow.schedulers.background` (default `true`). (#548)

### Changed
- `maxSuccessfulExecutions` / `defaultMaxStepExecutions` are now enforced (a loop that would exceed them fails the step). (#543)
- Compensation of a step that ran several times (forEach iterations, loop passes) runs once per completed run, newest first. (#543)
- Analytics count forEach iterations and loop passes as runs of their step; a forEach's container is not counted. (#543)
- Schema: migration V47 adds `iteration`, `superseded`, `loop_decision`, `parent_execution_id`, `item_index`, `scope_json`, `output_json` to `step_execution_entity`. (#543)
- The console's process listing and the REST listing share one `ProcessListingService`; `ProcessSummary` (and the JPA listing projection) now carry `businessKey` and `workflowDefinitionId`. (#527)
- No behaviour change: business-time reads go through the engine clock, which defaults to the system clock in the default zone. (#548)
- **Dependabot** auto-merges only patch and minor bumps; majors wait for review (#542). The local Dockerfiles' builder stage is back on `maven:3.9-eclipse-temurin-21` and Dependabot leaves the builder image alone (#549).
- **Dependencies:** gRPC 1.85.0, Tomcat 11.0.27, GitHub Actions `checkout` 7, `ghaction-import-gpg` 7 and `setup-helm` 5 (Node 24 runtimes), Astro markdown-remark 7.3.3.

### Fixed
- The stalled-step count and the definition graph's live count no longer count a forEach container, nor a process twice at one step. (#543)
- **A flaky git-import test** no longer races other builds over the shared temp directory: clones go to a configurable root (#546).

## [2.28.0] - 2026-10-18

### Breaking
- **`HTTP_CALL` credentials are bound to hosts** (#520). A step picks both its `url` and its `auth`, so `url: https://attacker.example, auth: payments-oauth` sent the operator's credentials to anyone who could write a definition. Now, checked in the worker before any secret is resolved or token fetched: a **named profile** is applied through a connection (bound to its base URL), or on an absolute URL only when the host matches the profile's new **`workflow.http.auth.<name>.hosts`** list (`api.partner.com`, `*.partner.com`) — or, with no `hosts`, when `workflow.http.allowed-hosts` is set (the host already passed it); a profile with `hosts` is restricted to them on connections too. An **inline `auth` block** with `${secret:…}` credentials is sent to an absolute URL only when `allowed-hosts` is set. Otherwise the step fails with the non-retryable `HTTP_FORBIDDEN_AUTH`, and the worker names at startup the profiles limited to connections. **Upgrade:** for each profile used on an absolute url, add `hosts: [<its API host>]`, or set `workflow.http.allowed-hosts`, or call through a `connection`; `workflow.http.credentials-to-any-host: true` restores the old behaviour (not recommended). Profiles used through connections need nothing.
- **Unsigned git-import webhooks are refused** (#520). `POST /workflow/webhooks/*`, `/forms/webhooks/*` and `/rules/webhooks/*` make the engine clone repositories and replace definitions, and with no `webhook-secret` they answered anybody. With repositories configured and no secret, they now answer `401` unless the application has a Spring Security filter chain or `workflow.message-api.allow-anonymous=true` — the engine REST API's rule. **Upgrade:** set `workflow.git-import.webhook-secret` (or `tasks.`/`forms.`/`rules.git-import.webhook-secret`) and the same secret in the git provider. The standalone apps (Spring Security on) are unaffected. The standalone forms and rules apps now also cap webhook bodies at `workflow.rest.max-body-bytes` (`413`).
- **The standalone apps no longer print a generated admin password** (#520). With no `SECURITY_PASSWORD`, the orchestrator, forms and rules apps printed a random admin password to stdout, where log aggregation hands it to anyone reading logs. They now log only that one was generated (nobody can log in). **Upgrade:** set `SECURITY_PASSWORD`. `apps/docker-compose.yml` sets it to `changeme` unless `SECURITY_PASSWORD` is exported; the Helm chart generates a Secret (below).
- **The rules engine's gRPC API is off by default** (#520). It is plaintext and unauthenticated (anyone reaching port 9090 can read every rule). `RULES_GRPC_ENABLED` now defaults to `false` in `rule-standalone-app` and `dev-app`, and the chart's `rules.grpcEnabled` to `false` — the port is then neither opened in the pod nor on the Service nor in the NetworkPolicy. **Upgrade:** runtimes with `rules.source=grpc` should switch to `rest`, or set `RULES_GRPC_ENABLED=true` / `rules.grpcEnabled=true` behind mTLS (service mesh) and `networkPolicy.enabled=true`.
- **The admin UI, MCP and rule-read endpoints refuse anonymous requests** (#519). In an application without Spring Security, the consoles — the admin UI (`/_workflow`, `/_workflow-admin`, `/_rules`, `/_forms…`, and every other Mateu UI of an application that mounts one, since the engine's `WorkflowMenu` and pages can be mounted in any of them), the MCP endpoints (Mateu's `/mateu/mcp`, and a Spring AI MCP server exposing the engine's tools), `GET /rules` / `GET /rules/{id}` and `/eventconductor/tasks/{group}/*.zip` — were open to anyone who reached the port: start, cancel and retry processes, edit schedules and triggers, read variables. They now follow the API's rule without the api key (a browser cannot send one): in with a Spring Security filter chain or `workflow.message-api.allow-anonymous=true`, otherwise `403` with a page (or JSON) saying what to do. The check judges the handler Spring MVC resolved, not the path, so encoded or `;parameter` spellings do not get past it; the application's own endpoints, the actuator and static resources are untouched, and an application without a console (a worker with Mateu pages of its own) keeps its UIs open. The engine's startup line now says how both the API and the consoles are protected. New `workflow.ui.enabled` (default `true`): `false` does not mount the admin UI at all (its routes answer `404`). Upgrade steps for an embedded application without Spring Security:
  - **reachable on a network**: add Spring Security (any `SecurityFilterChain` bean counts), or set `workflow.ui.enabled=false` if nobody needs the UI (and remove `WorkflowMenu` from your own Mateu UI), and switch an MCP server off with `spring.ai.mcp.server.enabled=false` if nobody needs it;
  - **isolated or development**: set `workflow.message-api.allow-anonymous=true` (the repo's testbench apps and the browser test suite now do).
  - **The standalone apps** (Spring Security on): unaffected.
- **Mateu 3.0-alpha.371 → 3.0-alpha.411: an embedded application that shows the engine's UI adds `@EnableWorkflowUi`** (#524). Mateu no longer component-scans all of `io.mateu`. That scan is what used to mount the engines' UI (`io.mateu.workflow.infra.in.ui`) in applications started with `@WorkflowEmbeddedApplication`, `@FormsEmbeddedApplication` or `@RulesEmbeddedApplication`, which leave that layer out on purpose.
  - Put `@EnableWorkflowUi` beside the embedded annotation when the application mounts `WorkflowMenu`, `FormsMenu` or `RulesMenu`.
  - `workflow.ui.enabled=false` still removes the UI however it was mounted, and the console access rule still applies.
  - The standalone apps, and any `@SpringBootApplication` under `io.mateu.workflow`, scan the UI themselves and need nothing.
  - A `@ComponentScan` declared on the application class replaces the embedded annotation's scans instead of adding to them. Put it on an imported class instead.
- **The task pages trust a forwarded bearer token only with `workflow.security.trust-forwarded-token=true`** (#524). Mateu 3.0-alpha.411 no longer reads the caller from an unverified token, so claiming, releasing and completing a task saw nobody signed in. The forms UI now asks the engine's own rule (`ForwardedTokenPrincipalResolver`):
  - the principal the application authenticated (Spring Security) comes first;
  - the token's `workflow.security.claims.*` are used only with the flag on, as for the engine's API.

  A deployment behind a gateway that verifies the token sets `WORKFLOW_SECURITY_TRUST_FORWARDED_TOKEN=true` on the forms pod.

### Upgrading
- **Migrations V45 and V46** run on start (Flyway): V45 adds process retention (`retention_json`, indexes); V46 adds `step_execution_entity.dispatch_count` and the `imported_definition_source` table.
- **Migration V45 backfills `process_entity.finished`** for terminal processes where it is NULL (one `UPDATE` with a correlated subquery over `step_execution_entity`). On a large table it may take a while and holds row locks on the rows it updates; run it in a quiet window.
- **Embedded applications** that show the engine UI: add `@EnableWorkflowUi`, and protect the consoles (Spring Security, or `workflow.message-api.allow-anonymous=true` when isolated). See Breaking.
- **`HTTP_CALL` with named auth profiles on absolute URLs**: list the hosts (`workflow.http.auth.<name>.hosts` or `workflow.http.allowed-hosts`), or call through a `connection`. See Breaking.

### Added
- **Process retention** (#523): finished processes are deleted once their retention has passed, so the database stops growing forever. A definition declares `retention: P30D` (every terminal status) or one per status (`retention: {completed: P30D, error: P180D, compensationFailed: forever}`) — ISO-8601 durations counted from the process end, or `forever`; the engine-wide defaults `workflow.processes.retention` and `workflow.processes.retention-by-status.<status>` apply where a definition says nothing, and are **off unless configured** (nothing is deleted on upgrade). A purge job (`workflow.processes.purge.interval`, 10 min; `batch-size`, `max-per-pass`; `enabled`) runs on one pod at a time (advisory lock 555666777) and deletes a process tree — a root and every child its `PROCESS` steps started — together, in one transaction, with its step executions, history, resources, trace context, sync invocation, process-index row and analytics ledger entries; the analytics daily rollups are kept. Never purged: a process that has not ended, a step at work, waiting to retry or queued on a lock, a lock held or awaited, an unsent outbox message, or a child on its own. `ERROR` processes are purgeable by their own retention and can no longer be retried once purged; a purged process's business key can be used again. Retention is metadata — no new version — and is read from the definition as it is at purge time. Memory and JPA persistence. `eventconductor.processes.purged{workflowDefinitionId,status}`, an INFO line per pass, and the definition's Summary tab shows the retention that applies. Validated by the engine and the Maven plugin (shared `RetentionRules`), in the schema (so both IDE plugins), exported, listed by the `listWorkflowDefinitions` MCP tool and editable in the graph editor's properties panel. **Migration V45**: `workflow_definition_entity.retention_json`; indexes `idx_process_retention (workflow_definition_id, status, finished)` — replacing V1's `idx_process_wf_def` — `idx_process_parent_step` and `idx_resource_process`. A cancelled process is now stamped with its end time (`finished`), like every other terminal status, and V45 backfills `finished` for terminal processes that have none (cancelled before 2.28) from their last step's end, else their start or creation — so old data is purgeable too.
- **Asynchronous request/response in one step: `awaitReply` on `HTTP_CALL` and `PUBLISH_EVENT`** (#521). A request step can now wait for its own reply — `awaitReply: {messageName, correlationExpression, onEvent?}`, the fields of a `WAIT_FOR_MESSAGE` — and the wait is armed in the same transaction that sends the request (the event's outbox row, the HTTP task's dispatch), so a reply can never arrive before the step is waiting: the race of a `WAIT_FOR_MESSAGE` placed after its request (#516) cannot happen, in memory, embedded JPA, Kafka and sharded modes (the step announces its message subscription like a `WAIT_FOR_MESSAGE`, and its `onEvent` destination is consumed). The step completes when the reply is correlated, its variables merged into the process; `timeout`, `deadline`, `retries` and `onTimeoutStepId` bound the whole exchange, and a retry sends the request again and re-arms the wait (a retried `PUBLISH_EVENT` gets a new CloudEvents id, `<step execution id>-<attempt>`). For `HTTP_CALL` the order of the response and the reply does not matter: a 2xx that comes first is recorded (its `output` mapped) and the step keeps waiting; a reply that comes first completes the step and the later response is ignored; a failed request before any reply fails the step as before. An `onEvent` reply keeps the receipt de-duplication of `onEvent` waits. Validated by the engine and the Maven plugin (shared rules in `definition-analysis`: only these two types, both fields required; `messageName`/`correlationExpression` written on an `HTTP_CALL`/`PUBLISH_EVENT` itself instead of inside `awaitReply` are still ignored, as before, and now draw a **warning** pointing at `awaitReply` — at import and in `mvn validate` — so existing definitions that carry them keep loading); in the JSON schema (and so the IDE plugins), and shown in the workflow graph (`⇄` badge, *Awaits reply* in the properties panel). The *Asynchronous Request/Response* guide now recommends it, with the `FORK` shape as the alternative.
- **Helm chart 0.2.0: workers and webhook gateway** (#518). `charts/eventconductor` can deploy the test worker (`worker`), the HTTP worker (`httpWorker`), the LLM worker (`llmWorker`) and the webhook gateway (`webhookGateway`), each disabled by default. They follow the chart's hardening (non-root, read-only root filesystem, all capabilities dropped, actuator liveness/readiness probes, resources) and get a NetworkPolicy when `networkPolicy.enabled` is set; the gateway gets a Service, an optional `/webhooks` ingress path and configurable NetworkPolicy sources. Credentials come only from `<component>.existingSecret` (loaded with `envFrom`), never from values. The gateway defaults to the Kafka transport; `transport: rest` requires `engineUrl` and a Secret holding `ENGINE_API_KEY`. Existing values and the default render are unchanged; `appVersion` stays as it was.

### Changed
- **Container images run on Java 25 LTS** (#524) (`eclipse-temurin:25-jre-alpine`), for every app and for both the release (`Dockerfile.ci`) and local Dockerfiles.
  - They were split between 21 and 26. Java 26 is out of support since 27 came out, and 27 is newer than Spring Boot 4.1 supports (17–26).
  - The code still targets Java 21, and the builder stages use `maven:3.9-eclipse-temurin-21`.
  - Dependabot now watches every app's Dockerfiles in one grouped PR and no longer proposes JDK major bumps.
- **The Maven plugin runs on Maven 3.6.3 and later again** (#524). Its `requiredMavenVersion` was derived from the Maven API it is compiled against, so bumping that API to 3.10.0 (#465) would have refused every build on Maven 3.9 or older.
  - The minimum is now stated: 3.6.3, checked with both goals on 3.6.3 and 3.9.0.
  - The API and the apps' Maven wrappers (#462) are back on 3.9.16, the Maven CI builds with, until the repository moves to 3.10 as a whole.

### Fixed
- **Late worker replies after a restart or a retry** (#522): restarting a process now sends `TaskCancellationRequested` to its steps still at a worker (as a cancel does), and every dispatch of a step execution carries an `attempt` — `TaskExecutionRequested.attempt`, echoed on `TaskStatusChanged.attempt` by `WorkerReply`, the embedded runtime and the rule runtime — so a late reply from the abandoned attempt (restart, operator retry, retry after a timeout) is dropped instead of being taken for the re-run's result. Both fields are appended and optional: a worker that does not echo it is answered unchecked, as before; a record pattern over either event needs the extra component. **Migration V46** adds `step_execution_entity.dispatch_count`.
- **Event triggers follow their definition** (#522): deleting a definition deletes the triggers created for it through the UI, REST or MCP and the pauses of all its triggers (re-creating the id resurrected them, out of `EventTriggerService.delete`'s reach); saving a definition that declares a trigger replaces an engine-created copy with the same key whatever the save path, not only on a file import.
- **Import provenance survives a restart** (#522): with `workflow.persistence=jpa`, what each git/directory source imported (workflows, and the forms and rules of an app running those engines beside it) is kept in `imported_definition_source` (**migration V46**) instead of in memory, so the first import after a restart archives a definition removed while the engine was down instead of leaving it ACTIVE with its schedules firing. A standalone forms or rules app keeps the in-memory registry.
- **Cancel cascade after a crash** (#522): a cancel arriving for an already-cancelled process (the redelivery after a pod died between committing the cancel and cascading it) runs the cascade again — children still running are cancelled, a parent step still waiting is failed — instead of doing nothing.
- **Analytics finishes behind the cursor** (#522): the projector looks again `workflow.analytics.rollup-lookback-seconds` (default 120) behind its finish cursors and folds what the counted-facts ledger does not hold, so a finish committed after the cursor passed it (a long transaction, clock skew between pods) is counted, once. Creations keep the cursor alone.
- **Portability** (#522): the process listing's definition (tag) and status filters no longer render `(?, ?) is null`, invalid on MariaDB/Oracle with two or more ids; `EventTriggerEntity` declares V40's `workflow_id` index for `ddl-auto` schemas; `POST /workflow/api/events/{destination}` answers `400` instead of `500` when the engine refuses the event's input further in. The configuration reference now says plainly that the migrations target PostgreSQL and H2, and lists the indexes a MariaDB/Oracle (`workflow.schema.enabled=false` + `ddl-auto`) schema has to create by hand.
- **Kafka security settings reach every client** (#525): the inbound domain-event consumer (`inbound-events-kafka`) and the webhook gateway's Kafka producer now inherit the application's Kafka security and TLS settings (`spring.kafka.security.*`, `spring.kafka.ssl.*`, `spring.kafka.properties.*`, `spring.cloud.stream.kafka.binder.configuration.*`), so they connect to SASL/TLS clusters. New per-client overrides: `workflow.events.consumer.properties.*`, `workflow.webhooks.kafka.properties.*`.
- **Webhook metrics stay bounded** (#525): `eventconductor.webhooks.received` no longer creates a meter series per requested URL: deliveries to unconfigured webhook endpoints are tagged `endpoint="_unknown"`.
- **`HTTP_CALL` body reads are bounded** (#526): the step's read timeout now covers reading the response body too. A server that sends headers and then stalls no longer blocks the worker past the timeout; the exchange is cancelled and its connection released.
- **`HTTP_CALL` body-read errors honour `retryOn`** (#526): an error while reading the response body (truncated or reset body, body timeout) now fails with `HTTP_IO` and respects `retryOn` (retried only when it contains `io`), just like a send failure.
- **`HTTP_CALL` OAuth2 token fetch is bounded** (#526): the token request's 10 s timeout now covers the token response body too, and a token response is capped at 64 KiB (or `workflow.http.max-response-bytes` if smaller).
- **The rule app starts with gRPC on** (#524, also in 2.27.1). Its stubs were generated by a protoc newer than the protobuf-java 4.35.1 the app runs on. protoc is back on 4.35.1, Dependabot leaves protobuf-java and protoc alone, and `RuleGrpcStubsLoadTest` loads a stub on the app's own classpath.

### Security
- **Hardening for 2.28.0** (#520) (see *Breaking* for the four changes that need action): credentials of `HTTP_CALL` auth profiles bound to hosts; unsigned git-import webhooks refused, and webhook bodies capped in the standalone forms and rules apps; generated admin passwords no longer printed — the Helm chart generates a `<release>-eventconductor-admin` Secret (kept across upgrades through `lookup`) for every app with security on and no `security.passwordSecret`; the rules gRPC API off by default and warned about when on. Also: the task-project download builds its `Content-Disposition` with Spring's `ContentDisposition` and refuses a group name outside `[A-Za-z0-9._-]` (`400`), so a name cannot inject header content; `Prefer: wait=N` on synchronous invocations is bounded before it is converted (a 20-digit wait was a `500`, a `Long.MAX_VALUE` one an overflow) and then capped at `workflow.sync.max-deadline-ms` as before; every first-party GitHub Action (`actions/*`, `github/codeql-action`, `gradle/actions`) is pinned to a commit SHA with its version in a comment, which Dependabot keeps updating.
- **Consoles of an embedded application without Spring Security** (#519) are no longer open to anyone who reaches the port: the admin UI, MCP, rule-read and task-project endpoints refuse anonymous requests unless `workflow.message-api.allow-anonymous=true` (see Breaking).

## [2.27.1] - 2026-10-18

### Fixed
- **The rule app starts with gRPC on.** `rule-standalone-app` (2.26.0 and 2.27.0) failed at startup with its default `RULES_GRPC_ENABLED=true`: the gRPC stubs were generated by protoc 4.36.1 while the app ships the protobuf-java 4.35.1 Spring Boot manages, and protobuf refuses generated code newer than its runtime ("Detected incompatible Protobuf Gencode/Runtime versions"). The stubs are generated with 4.35.1 again, and a test loads one on the app's own classpath. Workaround on 2.27.0: `RULES_GRPC_ENABLED=false`.

## [2.27.0] - 2026-10-18

### Breaking
- **`${secret:NAME}` in `HTTP_CALL` resolves only from `workflow.http.secrets`.** Before, a name not listed there fell back to any environment variable or Spring property of the worker, so a definition author could send a database password or a cloud credential to a host of their choosing. The fallback is now opt-in through a **new** property, `workflow.http.secrets-from-environment` (default `false`). To upgrade, list the secrets definitions may use (`workflow.http.secrets.PARTNER_TOKEN: "${PARTNER_TOKEN}"`), or set `workflow.http.secrets-from-environment: true` to keep the old lookup. A missing secret's error names `workflow.http.secrets.<NAME>`, and mentions the environment only when the fallback is on.
- **The engine's REST API refuses anonymous requests.** `/workflow/api/**` (messages, events, triggers, schedules, sync invocations) lets a request in when `workflow.message-api.api-key` matches its `X-Api-Key`, or no key is set and a Spring Security filter chain exists, or `workflow.message-api.allow-anonymous=true`; otherwise `401`. Before, an engine embedded without Spring Security and without a key answered anybody. Any filter chain counts as protection, **including one that permits everything** — a standalone app with `SECURITY_ENABLED=false` keeps its API open; set a key there if it is reachable. One check (`EngineApiAccess`) now serves every controller, and the startup log says which rule applies (and that the admin UI, MCP and rule-read endpoints are not covered by the key). Who has to act:
  - **Embedded engines without Spring Security**: set `workflow.message-api.api-key` (and send it as `X-Api-Key`), add Spring Security, or set `allow-anonymous=true` for an isolated deployment.
  - **The webhook gateway's `rest` transport**: set `ENGINE_API_KEY` (`workflow.webhooks.engine.api-key`) to the engine's `workflow.message-api.api-key`. It sends only `X-Api-Key`, so it targets an embedded engine with a key, not the standalone orchestrator (HTTP Basic).
  - **The standalone apps** (Spring Security on): unaffected — callers keep sending their HTTP Basic credentials.

### Upgrading
- **Analytics rollup on** (`workflow.analytics.rollup=true`): stop every 2.26.0 pod before the first 2.27.0 pod starts (Recreate), or re-run V43's `DELETE`s once the rollout is complete; see the Analytics entry under Fixed.
- **Large outbox** (`workflow.outbox.retention` unset keeps every sent row): V44 builds an index on `outbox_message_entity` without `CONCURRENTLY`. While it builds, inserts into the outbox wait, so the first 2.27.0 pod can take minutes to start on hundreds of millions of rows. Consider creating `idx_outbox_key_status_ts` concurrently by hand before upgrading (the migration then skips it), or turning retention on first.
- **Embedded engines**: set `workflow.message-api.api-key`, add Spring Security, or set `workflow.message-api.allow-anonymous=true`; list every `${secret:}` name under `workflow.http.secrets`. See Breaking.

### Fixed
- **Engine runtime** (#499): a retry is decided where the failure is applied, in the same transaction, so a sibling branch or the status recompute never takes an ERROR with retries left as final and starts a rollback; a redelivered ERROR/TIMEOUT no longer re-parks a step whose retry already ran; a process is COMPLETED only when every step is (199 of 200 rounded to 100% marked it COMPLETED with a step running), and COMPLETED no longer flips back to RUNNING on a late event; resuming a process runs under its lock (an intermittent optimistic-lock failure, and timers shifted twice on a second resume), and resuming a workflow resumes each process independently; a step-over or a correlated message that cannot get the lock in embedded mode is retried instead of dropped.
- **Domain events** (#498): a Kafka record with a blank id or source, or one that cannot be read, no longer blocks its partition; a trigger whose business key another workflow's process already holds records an ERROR receipt instead of a false STARTED (keys are unique across workflows — the docs' examples now include the workflow); `events.yaml` entries for a workflow not imported yet are kept and apply once it is; empty `variables` mean "none" in the UI and MCP as in the service; the standard Kafka `content-type` header is read; a signed generic webhook endpoint with a fixed `type` ignores the `CE-Type` header; index on `inbound_event_receipt (workflow_id, received_at)` (migration V42).
- **Events and imports review** (#515): an event matching an `onEvent` that arrives before its step waits is no longer refused as a duplicate on redelivery — the wait's receipt is written when a waiting step takes the message (the message carries the event's origin, in embedded, Kafka and sharded modes), so a redelivery of an event already taken is still a duplicate; a form or rule file that fails to import no longer gets its form/rule hard-deleted by the prune (same guard as workflows); concurrent git-import webhooks of the same source no longer race (imports run one at a time, pushes during one coalesce into one more run); an `events.yaml` or `cron.yaml` that cannot be read (IO error, over 5 MB) leaves the source's triggers, schedules and pauses as they were instead of deleting them; triggers created through the UI, REST or MCP and `events.yaml` entries get the filter/template check a definition's triggers get.
- **Webhook gateway** (#515): the body limit can no longer be skipped by spelling the path differently (`/webhooks;x=y/github`, `/%77ebhooks/github`); with `transport=rest`, an engine `400/404/413/422` is passed on with its status instead of a `502` the sender retries (the engine's answer still is not). An engine `401/403` stays a `502`: it means the gateway's api-key is wrong, and the sender should keep redelivering until that is fixed.
- **Locks, retries and resume** (#514): a process that ends in `ERROR`, `CANCELLED`, `COMPENSATED` or `COMPENSATION_FAILED`, or completes because every step completed, now releases the LOCK-step and `processLock` locks it holds, leaves every lock queue it waits in, and admits the next waiter (a failed saga keeps them until its rollback ends, so the next process on the key never sees it half undone) — before, only a step-over that itself decided the end released them, so a process failing or cancelled inside its critical section wedged the key until the lease reaper; resuming a paused process no longer erases the retry wake of a step waiting out its backoff (a step without a timeout was never retried and the process stayed `RUNNING` forever); a `PROCESS` step with `retries` runs a fresh child (`parent:<id>#2`, …) when its child failed, instead of waiting forever on the failed one (also for an operator retry or a restart; a retry after a timeout still re-attaches to the running child); in embedded JPA mode a failure inside the process lock propagates as itself instead of as a retryable "concurrent access", so a poison event is parked rather than retried forever; retrying a step refuses a `COMPENSATED`, `COMPENSATION_FAILED` or `COMPLETED` process like process retry does, clears the process's `finished` (analytics now retract the `ERROR` fact, durations are no longer stale) and keeps a paused process paused.
- **Build and docs** (#497): the Helm chart deploys 2.26.0 and the release fails early when `appVersion` lags; `workflow-e2e` is no longer published to Maven Central; consumer groups and topics in *Kafka topics* come from the code; `workflow.webhooks.*` in the configuration reference; LOCK/UNLOCK in *Step types*; README step types, modules and topics; `http-worker` and `webhook-gateway` in `apps/docker-compose.yml`.
- **Imports** (#504): a directory or git import in which some files failed no longer archives definitions — a file that cannot be parsed yields no id, so a typo pushed to git used to archive a running workflow. When files failed, nothing is pruned and the errors say so; the next clean import prunes as usual.
- **Process commands under the process lock** (#509): pause, cancel, retry, restart, resume and retry-step run their read-check-write under the process lock (resume already did since #499) and fail with a retryable `ConcurrentProcessAccessException` when it cannot be had, instead of interleaving with the relay moving the process. Pausing a workflow isolates each of its processes. The stalled-process report counts `AWAITING_RETRY` and `WAITING_ON_LOCK` steps as live, and the in-memory store implements it too.
- **Analytics** (#508, #507): a retried or restarted process — and a step the engine retried — is counted once; before, its first finish stayed in the rollup and the next one was added on top. `workflow.analytics.rollup=true` no longer fails to start (its repositories were never scanned) and its upserts no longer fail on PostgreSQL; the projector's lock no longer collides with the outbox relay's, and its thread stops with the context. **Migration V43** creates the ledger tables (`analytics_counted_process`, `analytics_counted_step`) and **empties the rollup tables and their cursors**, which the projector rebuilds by itself — reports read low until it has re-folded history (one cycle covers up to 200 000 rows per stream at the defaults). With `workflow.analytics.rollup=true`, **stop every 2.26.0 pod before the first 2.27.0 pod starts** (a `Recreate` rollout): a 2.26.0 projector still running after V43 refills the rollups without the ledger. If that happened, re-run V43's `DELETE` statements once the rollout is done.
- **MCP and REST** (#503): `getProcessLogs` reads the process's own log lines instead of scanning the whole table; a sync-invocation progress stream whose lookup fails is ended with the error instead of left open until the servlet timeout.
- **Webhook gateway** (#505): a signed generic endpoint without a signature-header name says which header it checked instead of "Missing or invalid null."

- **Outbox ordering across pods** (#510): with several relays (pods, or `relay-concurrency` > 1), two of a process's events could be claimed by different relays and reach Kafka out of order. After claiming, a relay now sends, per process, only the claimed rows that form an unbroken run from its oldest Pending event; the rest stay Pending for a later pass. A pass whose rows were all held back for ordering no longer backs off as if the broker were down. The claim statement itself is unchanged, and throughput matches 2.26.0. Index `idx_outbox_key_status_ts` replaces `idx_outbox_partition_status` (migration V44).

### Security
- **Review hardening** (#500): the OAuth2 token URL of an inline `auth` block goes through the SSRF guard and its response is capped; the guard also treats carrier-grade NAT, benchmark and reserved ranges and IPv6-embedded private IPv4 as internal, and refuses a host that does not resolve; schedules (create, update, run now) and event triggers (create, update) check the caller against the definition's `requiredScopes`/`requiredRoles` when flow authorization is on; the engine's own identity can no longer be impersonated by a caller named `system`; imports skip symbolic links, stay inside their root and refuse files over 5 MB; the webhook gateway caps request bodies (`workflow.webhooks.max-body-bytes`, 25 MB) and no longer tells a sender the engine's URL; a git source is keyed by its URL without credentials; third-party GitHub Actions with access to secrets are pinned to commit SHAs; the benchmark image runs as non-root.
- **No credentials in git import errors** (#502, #504): a failed clone of the workflow, task-contract, rules or forms repositories reported JGit's message, which names the URL with its user name — often a token — in the import result (UI, REST, MCP) and the error log. The message is sanitized like the URL; the raw exception only reaches the debug log.
- **Forms fail closed on an unreadable requirement** (#506): a form whose stored `requiredRoles`/`requiredScopes` could not be read was treated as unrestricted, opening its tasks to everyone. It now reads as a requirement nobody holds, logged as an error until the form is imported again.

### Docs
- **Asynchronous request/response guide** (`guides/request-response`): EC answering a request (trigger → `PUBLISH_EVENT`/`HTTP_CALL` reply with the correlation id) and EC asking and waiting. A `WAIT_FOR_MESSAGE` placed after the `PUBLISH_EVENT`/`HTTP_CALL` that sends the request can lose a fast reply in every mode; `FORK` the wait and the request so the wait is armed in the same transaction. End-to-end tests `RequestResponse*E2eTest` show both.

## [2.26.0] - 2026-10-17

The entries below were collected since 2.23.6 and shipped across 2.24.x, 2.25.x and 2.26.0; they were not split per release.

### Added
- **`LLM_CALL` — ask a language model from a workflow, without writing a worker.** A step's `llm` block names a connection and holds the prompts as templates over the process's data: `connection`, `model` (override), `system`, `prompt`, `temperature`, `maxTokens`, `responseSchema`, `output` (variable ← JEXL over `{text, json, usage, model, finishReason}`), `outputVariable`, `usageVariable`. The engine renders the prompts and dispatches the built-in task `llm-call@1` (topic `llm-calls` in kafka mode), so timeouts, retries, deadlines, compensation and cancellation work as for any worker step. See the new guide *LLM Calls*.
  - **`worker-llm`** serves it on Spring AI's chat models: Anthropic (`spring-ai-anthropic`) and OpenAI or any OpenAI-compatible endpoint (`spring-ai-openai`), both optional. Connections are configuration — `workflow.llm.connections.<name>`: `provider`, `model`, `api-key`, `base-url`, `temperature`, `max-tokens` (4096), `timeout` (PT60S), `structured-output` (`prompt` | `native`). A key or a `${secret:…}` in a definition fails the build and the import.
  - **Structured output**: with a `responseSchema` the answer must be one JSON document valid against it (JSON Schema 2020-12); it is parsed — a code fence tolerated — and validated, and an invalid answer fails the step with `LLM_INVALID_OUTPUT` and the errors (retried per `retries`).
  - **Failures**: a provider 4xx (bad request, bad key) is final, `LLM_<status>`; 408/409/429/5xx and timeouts (`LLM_IO`) are retried. The provider SDKs' own retries are off, so the step's `retries` are the one policy. Prompts and answers are never logged.
  - **Metrics**: Timer `eventconductor.llm.call` (`workflow`, `step`, `connection`, `model`, `outcome` = `success` | `error` | `invalid_output`) and Counter `eventconductor.llm.tokens` (`workflow`, `step`, `connection`, `model`, `type` = `input` | `output`), besides Spring AI's `gen_ai.client.*` observations. A step's token usage goes into `usageVariable` when asked for.
  - **`llm-worker-standalone-app`**: `worker-kafka` + `worker-llm` + both providers on topic `llm-calls`, so the pods holding the API keys scale and are network-policed apart; image built, scanned and pushed by the release workflow.
  - Schema, shared validation (`LlmCallRules` in `definition-analysis`, used by the engine and the Maven plugin), the graph (a violet node with a sparkle glyph, `connection · model` badge, read-only *LLM* field — in the definition view and both IDE editors), docs, AI reference files, and an example (`complaint-triage.ec`) in both IDE plugins.
- **Started by a domain event.** A definition can declare `triggers: [{id?, destination, type, filter?, businessKey?, variables?}]` beside `cronExpression`/`schedules`: a CloudEvent of `type` (exact or with `*` wildcards) arriving on a logical `destination` — the same `workflow.events.destinations.<name>.topic` names `PUBLISH_EVENT` uses — for which the JEXL `filter` holds starts a process, with a business key and initial variables rendered from the event (`id`, `source`, `type`, `subject`, `key`, `data.x`, `extensions`…; defaults: a key derived from the event's source and id, and `data`'s top-level members). As for schedules: only ACTIVE definitions start, a paused definition's process is born PAUSED, a paused trigger starts nothing and does not replay. Validated in the engine and the Maven plugin (`EventTriggerRules`), in the schema, persisted (`triggers_json`) and in the version hash only when present.
- **Waiting for a domain event.** A `WAIT_FOR_MESSAGE` can declare `onEvent: {destination, type, correlationKey?, filter?, variables?}`: a matching event becomes the step's message — its `messageName`, with the correlation key (`correlationKey` template; default the record key, else the subject) and variables it renders — so `correlationExpression`, `deadline`, `timeout` and `onTimeoutStepId` apply unchanged and the message API still completes the wait.
- **Every event used once.** A receipt per receiver (trigger, or message + key) and CloudEvents `source` + `id` — table `inbound_event_receipt` (migration V39) with `jpa`, in memory otherwise, kept `workflow.events.receipts.retention` (7 days) — keeps a redelivered event from starting a second process or being correlated twice; the default business key closes the window between the hand-over and the receipt. A filter or template that fails records an `ERROR` receipt.
- **How events arrive.** Kafka mode: the engine consumes the topics of the destinations triggers and waits name (group `workflow.events.consumer.group`, `latest` by default, recomputed every `workflow.events.consumer.refresh-interval`), reading CloudEvents in binary, structured or plain form. Any mode: `POST /workflow/api/events/{destination}` (a structured CloudEvent; answers what it started and delivered) and the MCP tool `publishInboundEvent`. Embedded: `InboundEventService.receive`, an `InboundEvent` published as a Spring application event, and this engine's own `PUBLISH_EVENT`s looped back (`workflow.events.loopback`).
- **Operating them.** **Workflow → Event triggers** (pause/resume, kept in `event_trigger_pause` across re-imports) and **Workflow → Received events** (what each event started, delivered or why not); a **Triggers** tab on the definition page; `GET /workflow/api/triggers`, `POST /workflow/api/triggers/{workflowId}/{triggerId}/pause|resume`, `GET /workflow/api/events/received`; MCP `listEventTriggers`, `pauseEventTrigger`, `resumeEventTrigger`, `listReceivedEvents`; metric `eventconductor.events.received{destination,outcome}`. The graph draws a ⚡ on the START node of a triggered workflow and `⚡ <type> ← <destination>` over a wait fed by an event, with read-only panel fields. Guide: *Starting on and waiting for domain events*.
- **`events.yaml`.** The same event triggers, each naming the workflow it starts (`[{id?, destination, type, workflow, filter?, businessKey?, variables?}]`, or that list under a single `triggers:` key), can live in an `events.yaml`/`events.yml` next to the definitions: `classpath:/workflows/events.yaml`, an imported directory or a git repository — so linking a domain event (a CDC stream, a partner's events) to a workflow is not a change to the workflow. It is never read as a workflow definition. Each import replaces its source's entries, so a removed entry stops firing; an entry with an invalid destination, type or id, an unknown key, an unknown workflow, or an id declared twice for one workflow is logged and skipped; a file that cannot be read leaves the source's previous entries in place. Entries live in memory with `workflow.persistence=memory` and in the new `event_trigger` table with `jpa` (migration V40). A file trigger is matched, receipted, keyed and paused exactly like a definition's (`EventTriggerCatalog`: the definition's own triggers first, then its file entries; an id the definition already declares makes the entry a listed, never-firing duplicate), and a pause whose trigger disappeared is removed on import. Validated by the engine and the Maven plugin (new `events-schema.json`, `EventTriggerRules`; the plugin also fails on an entry naming a workflow not defined in the workflows directory); the VS Code and IntelliJ plugins validate `events.yaml`/`events.yml` against the same schema. **Workflow → Event triggers** and the definition's **Triggers** tab gain a **Source** column; the trigger views of the REST API and MCP carry `origin`, `source`, `sourceLabel`, `declaredIn` and `duplicateOf`; new gauge `eventconductor.events.triggers{origin}`.
- **Event triggers you can create, edit and promote — from the admin UI, the REST API and MCP.** **Workflow → Event triggers** creates triggers (source `UI/API`: id, workflow, destination, type, filter, business key, variables) and gives each one its own page with Pause/Resume, Edit and Delete (only for the ones created there) and the trigger's `events.yaml` entry to promote it to git; the listing filters by where a trigger is declared. The same through `POST /workflow/api/triggers`, `PUT`/`DELETE /workflow/api/triggers/{workflowId}/{triggerId}`, `GET …/yaml`, and the MCP tools `createEventTrigger`, `updateEventTrigger`, `deleteEventTrigger`, `exportEventTriggerYaml`. A trigger created this way is kept under source `ui` in `event_trigger` (memory with `workflow.persistence=memory`), matched and keyed like a declared one, and listed after its workflow's file-declared triggers; a file that later declares the same `<workflow>/<trigger>` takes it over on import (its pause carries over) and the stored copy is deleted. Gauge `eventconductor.events.triggers{origin=api}`.
- **Webhooks in — `webhook-gateway`.** A new module and standalone app (`webhook-gateway-standalone-app`, image built, scanned and pushed by the release workflow) that exposes `POST /webhooks/{endpoint}` per configured sender, verifies the delivery's signature, turns it into a CloudEvent and publishes it on the endpoint's destination — in binary mode on the destination's topic (`transport: kafka`, the default; a producer of its own, `acks=all`, awaited) or through the engine's `POST /workflow/api/events/{destination}` (`transport: rest`). Providers: **GitHub** (`X-Hub-Signature-256` required, `X-GitHub-Delivery` as the id so a redelivery is the same event, `X-GitHub-Event` + `action` as the type: `com.github.pull_request.opened`, the repository as subject and key, `githubevent`/`githubaction`/`repository`/`sender` extensions) and **generic** (optional HMAC-SHA256 in a named header; type, id and subject from `CE-*` headers or the endpoint's configuration). Answers 202/401/404/400/5xx so a sender may redeliver. Counter `eventconductor.webhooks.received{endpoint, outcome}`. The engine is untouched: a trigger on the destination, in a definition, an `events.yaml` or created from the UI, starts the workflow. Guide: *Starting a workflow from a webhook*.
- **IDE plugins 0.1.25** (VS Code and IntelliJ): validate `events.yaml`/`events.yml` against `events-schema.json`, and definitions against the current schema — event `triggers`, `onEvent` on `WAIT_FOR_MESSAGE`, `tags`, `LLM_CALL`.
- **Definition tags.** A definition can declare `tags: [billing, team:payments]` — short labels (letters, digits, `.`, `_`, `:`, `/`, `-`; each once) for finding and grouping definitions and their processes. Metadata: changing them mints no version. Persisted with the definition (`tags_json`, migration V41), validated by the engine and the Maven plugin (`TagRules`), in the schema and both IDE plugins. The **Definitions** page shows them (the search box matches them) and the definition's Summary tab lists them; the **Processes** page gains a **Tag** filter (the processes of every definition carrying it); `listWorkflowDefinitions` (MCP) returns them.
- **The Kafka consumer of domain events is its own module, `inbound-events-kafka`.** The engine matches CloudEvents on destinations (`InboundEventService`) and no longer carries the consumer that reads them from Kafka; `InboundEventKafkaAutoConfiguration` wires it when `workflow.mode=kafka`. `orchestrator-standalone-app`, `dev-app` and the distributed e2e suite include it; an application of your own running the engine in kafka mode adds `io.mateu.workflow:inbound-events-kafka` to consume event triggers' and `onEvent` waits' topics. Configuration (`workflow.events.consumer.*`) unchanged. **Upgrading from 2.25.x:** an application of your own that runs the engine with `workflow.mode=kafka` and uses event triggers or `onEvent` waits must add the `inbound-events-kafka` dependency, or those topics are no longer consumed.
- **Scheduled starts with parameters.** A definition can declare `schedules: [{cron, zone?, variables?}]` — several cron schedules, each read in its own IANA zone (default `workflow.time.zone`) and starting the process with its own initial variables. `cronExpression` keeps working unchanged as the shorthand for one schedule without variables (same JVM zone, same business key), and both may coexist.
- **`cron.yaml`.** The same schedules, naming the workflow they start (`[{cron, workflow, zone?, variables?}]`, or that list under a single `schedules:` key), can live in a `cron.yaml`/`cron.yml` next to the definitions: `classpath:/workflows/cron.yaml`, an imported directory or a git repository. It is never read as a workflow definition. Each import replaces its source's entries, so a removed entry stops firing; an entry with an invalid cron or zone, an unknown key, or an unknown workflow is logged and skipped. Entries live in memory with `workflow.persistence=memory` and in the new `cron_schedule` table with `jpa` (migration V37, which also adds `workflow_definition_entity.schedules_json`), so every pod's scheduler reads the same set.
- Business keys stay deterministic and distinct per schedule — `<id>-cron-s<index>-<occurrence with offset>` for a definition schedule, `<id>-cron-f<hash of cron, zone, variables>-<occurrence with offset>` for a `cron.yaml` entry — and the last fire is tracked per schedule, not per definition. Missed occurrences are still skipped, not replayed; editing a schedule restarts its clock instead of replaying the new expression.
- Validation shared by the engine and the Maven plugin (`ScheduleRules` in `definition-analysis`): invalid cron or zone in `schedules` rejects the definition; the plugin also validates `cron.yaml` (new `cron-schema.json`) and fails on entries naming a workflow not defined in the workflows directory. The VS Code and IntelliJ plugins validate `cron.yaml`/`cron.yml` against `cron-schema.json`.
- The definition detail page has a **Schedules** tab: every schedule of the workflow (`cronExpression`, `schedules`, `cron.yaml` entries) with its zone, variables and next start.
- **Schedules you can consult, operate, create and edit — from the admin UI, a REST API and MCP.** A new **Workflow → Schedules** page (admin console and `WorkflowMenu`) lists every schedule, one per id, wherever it is declared — workflow, cron and the cron in words, zone, next start, source (`Definition`, `cron.yaml (git|directory|classpath)`, `UI/API`) and status — and creates new ones; each schedule has its own page. The same through `/workflow/api/schedules` (list, get, create, update, delete, pause, resume, run-now, yaml; same optional `X-Api-Key` as the message API) and the MCP tools `listSchedules`, `getSchedule`, `createSchedule`, `updateSchedule`, `deleteSchedule`, `pauseSchedule`, `resumeSchedule`, `runScheduleNow`, `exportScheduleYaml` and `listWorkflowDefinitions`, all over one `ScheduleService`.
  - **Any schedule** can be paused and resumed — the pause is kept by schedule id in the new `cron_schedule_pause` table (migration V38), so it survives re-imports of the file that declares it — and **run now**: one process immediately, paused or not, through the scheduler's own door, under `<workflow>-cron-manual-<id>-<instant>`.
  - **Schedules created from the UI/API/MCP** are the engine's (source `ui` in `cron_schedule`, new `schedule_id` column; in memory with `workflow.persistence=memory`): editable and deletable there, never touched by an import. File-owned ones are changed in their file.
  - **Optional `id` on every schedule** — in a definition's `schedules` and in `cron.yaml` entries (schemas, `ScheduleRules`, the Maven plugin and the IDE validation through the schemas). One schedule per id; a duplicate is reported. Without one the engine derives a stable id from the workflow and the content. A schedule with an id starts `<workflow>-cron-<id>-<occurrence>`, whoever declares it; the others keep their keys.
  - **Lifecycle: create in the UI → try it → promote to git → git owns it.** A schedule's page (and `GET …/{id}/yaml`, `exportScheduleYaml`) gives its `cron.yaml` entry. When an import brings a file entry with that id, what comes from git overwrites what was set in the UI: the stored copy is deleted, the file's values and source take over, the pause carries over, and the business keys do not change, so no occurrence fires twice. An entry that disappears from its file is deleted with its pause.
  - The definition page's **Schedules** tab lists the schedules created from the UI too, with their status, each id a link to the schedule's page.
- **`*.workflow.yaml` and `*.ec.yaml` (and their `.yml` twins) as workflow-definition names**, for whoever wants to keep the `.yaml` extension every tool understands. Both IDE plugins open them in the graph editor and validate them against the workflow schema, as they do `.ec`; the engine imports them as the YAML they are. The compound suffix is not part of the name: a file that declares no `id` is imported as `order` from `order.workflow.yaml`, not `order.workflow`.
- **A step's whole name under the pointer.** A node shows the first 22 characters of its name; hovering it now shows the whole name with the step's id and type, in a card drawn in the graph's own light/dark palette — in the definition view, both IDE editors, and the process page (whose diagnostic card gains the id and type, and which shows the name card on steps the run has not reached). The card takes no pointer events, so click, drag and line drawing are unchanged.
- **"Export Graph as SVG" in the IDE editors.** VS Code: the `EventConductor: Export Graph as SVG` command, in the graph editor's title bar and the command palette. IntelliJ: a toolbar button beside the editor/split/graph toggles. Both go through the graph's own export and save beside the definition as `<file>.svg`.

### Changed
- A file named `cron.yaml` or `cron.yml` under `workflows/` (or an imported directory) is no longer read as a workflow definition. Rename a definition that used that name.

### Fixed
- **Kafka mode: an `HTTP_CALL` without a `topic` was dispatched to `downstream`**, where no HTTP worker listens, while its cancellation went to `http-calls`. The dispatch now goes to the built-in task's own default topic (`http-calls`, and `llm-calls` for `LLM_CALL`), like the cancellation.
- **A definition file's `status: DISABLED`/`ARCHIVED` was dropped by the classpath loaders and by the directory import of a file without an `id`**: they rebuilt the definition through a constructor that declares it ACTIVE, so such a definition ran (and its schedules fired). The declared status is now kept.
- **IntelliJ: `.ec` files opening as plain text, without validation.** The plugin added `.ec`/`.ecform`/`.ecrule`/`.ectask` to the YAML file type, and once the IDE had recorded `<removed_mapping ext="ec" type="YAML" approved="true"/>` in its `filetypes.xml` it stripped that association on every start, whatever plugin version was installed — no YAML PSI, so no highlighting and no schema validation. The extensions now have a file type of their own, **EventConductor** (language YAML), which that entry does not touch. The plugin also builds again (a Kotlin visibility error in the task actions), and has headless platform tests (`./gradlew test`).
- **VS Code: `.ecrule` and `.ectask` were never validated, and `.ec`/`.ecform` only once a graph or form editor had been opened.** The schemas were contributed with `jsonValidation`, which the Red Hat YAML extension ignores for YAML documents, and the API registration only runs when the extension activates. They are now contributed with `yamlValidation` too.
- **`classpath:/workflows/*.{yaml,yml}` matched every file.** Spring's `AntPathMatcher` has no brace alternation — it read `{yaml,yml}` as a variable matching any extension — so each `.json` and `.ec` definition was read a second time (through the YAML parser) and stray files such as a README were tried as definitions. The classpath loaders now use one pattern per extension. In `memory` mode they also load `.ec` files, which only the `jpa` importer did. The same pattern was fixed in the classpath rule source (`classpath:/rules/`, which now also reads `.ecrule`, as the directory import already did) and in both classpath task-contract loaders (`classpath:/tasks/`).
- **The SVG export is only the graph.** Selection, link-drawing and focus highlights, native tooltips, edge hit targets and Lit's markers no longer end up in the file; colours are read with transitions and animations off — exported from a dark host, the file came out different from the light one, with strokes caught mid-transition — and a resolved `color-mix()` (the heatmap tint) is written as `rgb()` rather than `color(srgb …)`, which Inkscape and office suites do not read; uppercase captions are written in uppercase.
- **A task's own page, `/forms/task/{id}`, opens again.** Since the Mateu 3.0-alpha.331 bump turned its `@Route` into `@UI`, the page was an app of its own at the literal path `/forms/task/:_taskId`, and the route inside `/_forms` answered "Not found." — the tasks list's Run led nowhere and a task could not be claimed or completed from the UI. The route is now registered in Mateu's route registry (`FormsRoutes`), with the tasks list's, so both answer through either front door of the pod (`/_forms` and `/_forms-admin`).
- **Claiming a task claims it for the caller.** The task page wrote `miguel` as the assignee of every task it claimed, so Complete — enabled only for the assignee — was nobody's to press. It now takes the signed-in user, does not take a task already claimed by someone else, and refuses a completion from anyone but the assignee (as Tasks v2 already did).
- **Completing a task returns to the list of the console it was done in**, instead of always to `/_forms`.

## [2.23.6] - 2026-10-03

### Security
- **jackson CVE-2026-89407, CVE-2026-91776, CVE-2026-91777** (high: denial of service in jackson-core/databind): the apps pin jackson 3.1.7 (3.1.6 before), and the projector jackson 2.22.3 (2.22.2 before). 2.23.5's release stopped at the Trivy gate on these: its Maven artifacts are on Central, its images were never pushed — 2.23.6 carries 2.23.5's change with its images.

## [2.23.5] - 2026-10-03

### Fixed
- **Process diagrams in dark mode.** The workflow graph follows the host page's theme; in a dark console its nodes, edges and labels were drawn for a light background. (#447) Maven artifacts only — see 2.23.6.

## [2.23.4] - 2026-09-30

### Fixed
- **LOCK on a free key under contention, for real.** 2.23.2/2.23.3 retried the lost first INSERT in a "new" transaction — but the engine acquires a lock inside the transaction of the step over the process, so the inner template joined it and it was still aborted (25P02); the step was parked on the dead-letter topic as before. The INSERT now runs under a savepoint, rolled back to on the duplicate key, and the FOR UPDATE retry runs in the same, still usable, transaction. DIST-30 now acquires inside an outer transaction, as the engine does (it fails on 2.23.3's code with the production error).

## [2.23.3] - 2026-09-30

### Security
- **jackson-databind CVE-2026-68497** (high, CPU denial of service via unbounded numeric parsing): the apps pin jackson 3.1.6 (Boot 4.1.1's BOM brings 3.1.5), and the projector jackson 2.22.2 (2.21.5 otherwise). 2.23.2's release stopped at this Trivy gate: its Maven artifacts are on Central, its images were never pushed — 2.23.3 carries the same LOCK fix with its images.

## [2.23.2] - 2026-09-30

### Fixed
- **LOCK: two processes taking a free key at the same instant no longer break on PostgreSQL.** The first acquirers of a key race on the `process_lock` INSERT; the loser caught the duplicate key and retried *in the same transaction*, which PostgreSQL had already aborted (`25P02 current transaction is aborted`). The step's event was parked on the dead-letter topic and the process stayed PENDING for good. The retry now runs in a new transaction, where the winner's row is visible and the loser queues behind it. Found in ec-demo1: a check-in and the charge of its extra, started by one desk action. Covered on PostgreSQL (DIST-30).

## [2.23.1] - 2026-09-28

### Fixed
- **worker SDK: bean names no longer clash with an application's.** Every bean `worker-api`, `worker-kafka` and `worker-embedded` contribute is now namespaced (`eventconductorTaskDispatcher`, `eventconductorTaskRegistry`, `eventconductorWorkerReplySink`, `eventconductorCancelledTasks`, …) and backs off by type (`@ConditionalOnMissingBean(TaskDispatcher.class)` etc.). An application with its own bean called `taskDispatcher` failed to start with `BeanDefinitionOverrideException`.
- **worker SDK: no global `ObjectMapper` bean.** `worker-api` registered a plain fallback `workerApiObjectMapper` that could become the application's mapper (no `java.time` support — dates stopped parsing) or compete with a library's ("expected single matching bean but found 2"). Variables are now bound with a mapper private to the SDK (JSR-310 enabled, unknown properties ignored), never an autowire candidate; `TaskDispatcher` has constructors without a mapper. Contract `date`/`datetime` attributes now bind to `LocalDate`/`LocalDateTime` and are written back as ISO strings.
- **worker SDK: handler lookup by contract id, with or without version, and a stepId fallback that resolves.** Registrations are keyed `<id>@<version>`, so the stepId fallback could never match. Precedence is now: `taskId` `<id>@<version>` exactly (a version not served is never swapped for another); `taskId` `<id>` → highest registered version; and, only when the `taskId` is blank (an `ACTION` with no `task:`), the `stepId` matched the same way. See *Task contracts → How a worker finds the handler*.
- **worker SDK: variables are typed by the contract, not by how they look.** A value was read as JSON whenever it parsed as JSON, so a `string` locator `12E45` arrived as `1.2E46`. The declared type of the input attribute now decides: textual types (`string`, `date`, `datetime`, enums, …) get the raw value; numbers, booleans, objects and arrays are read as JSON; no declared type (`Object`, a `Map<String, Object>` input) keeps the raw string. Variables the input does not declare are ignored instead of failing the binding.
- **The definitions push webhook reloads task contracts too.** `POST /workflow/webhooks/{provider}` re-imported only `workflow.git-import` repositories; it now also re-imports the matching `tasks.git-import` repositories, **before** the workflows (a step's `task:` reference resolves at import). The signature is checked with `workflow.git-import.webhook-secret`, or `tasks.git-import.webhook-secret` when only that one is set.
- **worker-kafka commits a task's offset only after its reply is published.** The consumer was reactive: handlers ran on another thread while the record's offset was committed as soon as it reached the `Flux`, so a crash between the commit and the reply lost the task. `consumeWorkerEvent` is now an imperative `Consumer<Message<DomainEvent>>`: the handler runs and its reply is published on the listener thread before it returns, and a refused reply is rethrown so the record is not committed (at-least-once). Parallelism comes from the binding's `consumer.concurrency`. Covered against an embedded broker.

## [2.23.0] - 2026-09-27

### Added
- **A process can join its caller's trace.** A `ProcessCreationRequested` carrying a W3C context — `traceparent` (and optionally `tracestate`, `baggage`) as Kafka record headers, or in the new optional `traceContext` field — starts a process whose trace is the caller's: the engine keeps the context (`process_trace_context`, migration V35) and anchors the process to the caller's span instead of the id-derived anchor, so its step-overs, dispatches, recorded process and step spans all sit under the caller. Every record the engine publishes for the process — tasks, outbox-relayed events, `PUBLISH_EVENT`s, child creations — carries `traceparent`/`tracestate`/`baggage` headers (raw bytes) continuing that trace. `worker-kafka` runs each handler in a `CONSUMER` span under the task's headers and exposes them as `TaskContext.traceContext()`; `TaskDispatcher.dispatch(task, traceContext)` and the `TaskTracing` hook do the same for other transports. New span `eventconductor.create-process`; `step-over` is tagged with the workflow id, business key, resulting process status and the steps it moved, `dispatch-step` with the step and workflow ids. Only while tracing is on (no `Tracer`: nothing stored, looked up or added); `workflow.tracing.join-caller-trace=false` opts out. No change to any message for a producer that sends no context; synchronous invocations keep their linked-traces design. See *Observability → Joining the caller's trace*.

### Changed
- Mateu 3.0-alpha.362 → 3.0-alpha.368 (the engine UI and every app). Brings listing row details (`@Details`), UUID cells shortened to their last block, and Vaadin/Redwood layout fixes.
- The workflow definitions listing and the task contracts listing show a long description on one line, cut at a word with "…"; the whole description opens under the row when it is clicked.

### Fixed
- LOCK/UNLOCK steps and `processLock` failed on PostgreSQL at the first acquire: the lock row id joined the lock name and key with a NUL, which PostgreSQL refuses in any text value. The id is now `<name length>:<name>:<key>` (e.g. `7:booking:MRU01/ABC123`) — printable and still unambiguous whatever the name or key contain. Migration `V36` widens `process_lock.id` to 520; a lock an H2 database held under the old id is rewritten before the first lock operation, so it keeps excluding across the upgrade. Now covered on PostgreSQL by the distributed suite (DIST-30).

## [2.22.1] - 2026-09-25

### Security
- freemarker 2.3.34 → 2.3.35 in the orchestrator, forms, rules, worker and dev apps (CVE-2026-84939, critical: path traversal via a malformed locale identifier). It arrives through Mateu's annotation processor; the 2.22.0 images were stopped by the release's Trivy gate and never published — 2.22.1 is the same release with the fix.

## [2.22.0] - 2026-09-25

### Added
- **Moments** — "3 days before check-in, at 09:00 hotel time", from the process's data: `{date, offset, at, zone}` (or a date template). Offsets in days and up are calendar arithmetic in the zone, DST-safe. `workflow.time.zone` sets the zone for dates that carry none (default: the JVM's, as before).
- **TIMER `until`** — wait for a moment; `ifPast: fire | timeout` decides what a moment already past does (`timeout` follows `onTimeoutStepId` or fails, without retries).
- **`deadline` on any waiting step** (ACTION, USER_TASK, RULE, WAIT_FOR_MESSAGE, PROCESS, HTTP_CALL) — a moment by which it must finish; a timeout that retries do not extend; with `timeout`, the earlier wins.
- `until` timers and `deadline`s **follow the process's variables**: a moved check-in moves them (logged); a cleared date keeps the armed moment.
- The workflow graph shows a TIMER's moment, and a step's deadline.

### Changed
- Mateu 3.0-alpha.340 → 3.0-alpha.362 (the engine UI and every app). The apps' Keycloak bootstrap now refreshes the token and retries on a 401, and goes to the login when the session is gone.

### Fixed
- The process page showed `${state.invocation.message}` in a badge for every process not invoked synchronously (Mateu rendered a null `Status` field's template); fixed in Mateu 362.
- The process graph drew every step the run had not reached yet with the marching "waiting" border, as if the process were waiting on all of them; only steps that are really waiting (started, or queued for a retry) march now, and the rest are dimmed as not visited.

## [2.21.0] - 2026-09-24

### Added
- **`HTTP_CALL` step** — call an HTTP endpoint and map the response (`output`: JEXL over status, headers, body) into variables, without writing a worker. Named connections (`workflow.http.connections`) or absolute URLs; auth from the connection, a named profile (`basic`, `bearer`, `api-key`, `oauth2-client-credentials`) or inline with `${secret:NAME}` credentials only; `allowed-hosts` and an always-on block of internal addresses for absolute URLs; `retryOn` (default `[5xx, io]` — a 4xx is final); `Idempotency-Key` = the step execution id. Executed by the built-in task `http-call@1`.
- **`worker-http`** module (the `http-call@1` task, auto-configured) and **`http-worker-standalone-app`** (image) serving topic `http-calls` in kafka mode. Metric `eventconductor.http.calls`.
- **`PUBLISH_EVENT` step** — publish a domain event from the process's state through the outbox (published iff the step completed). Destinations are logical names mapped by `workflow.events.destinations`; CloudEvents 1.0 on Kafka (binary by default, structured or plain); embedded mode hands it to an `ExternalEventPublisher` bean (default: a Spring `ExternalEventPublished` application event).
- **Payload templates** — JSON/YAML with sandboxed `${JEXL}` leaves (typed single-expression leaves) or text; used by `REPLY` (`replyTemplate`), `PUBLISH_EVENT` and `HTTP_CALL`; validated at build time and on import.
- **Non-retryable failures** — a worker can mark a failure final (`TaskFailure(code, reason, false)`, or the reason prefix `[non-retryable] `); the engine skips the step's remaining retries.
- The workflow graph shows `HTTP_CALL` and `PUBLISH_EVENT` nodes.

### Fixed
- A step that times out and routes to its `onTimeoutStepId` no longer rolls the saga back: the process used to both follow the on-timeout route to its end **and** compensate the completed steps, ending `COMPENSATED` with its `END` cancelled.

## [2.20.0] - 2026-09-24

### Added
- **Synchronous invocation of durable processes — a caller starts a process over HTTP, waits up to a
  deadline and receives the reply the process itself emits.** New step type **`REPLY`** (from
  `replyVariables` or a JEXL `replyExpression`; engine-internal, recorded on the process in the
  transition that reaches it; before `END` it is the result, earlier the caller is answered while the
  process continues) and definition-level **`syncInvocation`** `{enabled, onFailure, onLockBusy,
  defaultDeadlineMs}`. `POST /workflow/api/definitions/{id}/invocations` (`Idempotency-Key` required,
  `Prefer: wait=N`) answers 200 with the reply, 202 + `Location` when the deadline passes first (the
  process carries on; `GET /workflow/api/invocations/{id}` serves the reply later), or 502 with a
  failure outcome — `FAILED` with the rollback `IN_PROGRESS` (default `REPLY_IMMEDIATELY`) or
  `COMPENSATED` / `COMPENSATION_FAILED` once it ends (`REPLY_AFTER_COMPENSATION`); `CANCELLED`;
  `COMPLETED_WITHOUT_REPLY` (200). A retry with the same key lands on the same process. `Accept:
  text/event-stream` streams `status`/`step`/`log` events and ends with `reply` (resumable with
  `Last-Event-ID`). `onLockBusy: FAIL` refuses 409 without creating an instance when the
  `processLock` is held. Validation (engine and Maven plugin, same code in the new
  `definition-analysis` module) guarantees at most one `REPLY` per run. **Fast path:** the receiving
  node drives the new process inline — every transition still written to the outbox, its rows claimed
  by that node so no relay races it; a node that dies mid-drive has its claims handed back to the
  relay. **Cross-node wake-up** via PostgreSQL `LISTEN/NOTIFY` issued in the reply's transaction, with
  a poll fallback on any database. Sharded: invocations are placed on the receiving shard. Metrics
  `eventconductor.sync.*`, span links between the caller's and the process's traces, a Synchronous
  badge and Reply tab in the process view, Grafana panels. Migrations V31–V33. Measured (one machine,
  PostgreSQL + Kafka in containers): two nodes with Kafka workers, p99 request → reply 251 ms → 22 ms.
  See `guides/synchronous-invocation` and `SYNC-INVOCATION-PLAN.md`.

### Fixed
- **A default step timeout no longer strips the process lock and the flow-authorization
  requirements from a process's definition snapshot.** `StepTimeoutDefaults` rebuilt the definition
  through a narrow constructor whenever `workflow.default-step-timeout-ms` was set, silently dropping
  `processLock`, `requiredScopes` and `requiredRoles`.

## [2.19.0] - 2026-09-24

### Added
- **The forms engine announces its human tasks.** Every task opened, completed or cancelled is
  published as a `HumanTaskChanged` (in `shared`: task, form and its name, process, step, status, the
  roles its form requires, who holds it) on the `humanTasks` binding — topic `human-tasks` in the
  standalone app, `FORMS_HUMAN_TASKS_TOPIC` to change it. It is for whoever keeps a person's work in
  one place — an inbox or notification centre that shows a task next to the other things waiting
  for that person — without polling the forms engine. Best effort, published after the task is
  saved: a broker that refuses it makes an inbox lag, never a task fail to open or close.

## [2.18.0] - 2026-09-20

### Added
- **Sharded message routing (phase 1): messages start to reach only the shards that can correlate
  them, instead of every shard.** Behind `workflow.sharding.message-routing.enabled` (default false;
  with it off, or with sharding off, behaviour is exactly as before). A single `MessageRouter` — used
  by both the external-message path (`MessageDispatcher`) and the `SEND_MESSAGE` relay — routes each
  message: a `MessageClassifier` derives, from the `WAIT_FOR_MESSAGE` steps of every imported
  definition, whether a message name correlates by business key or by expression; a business-key
  message is sent to the shard the placement store owns that key on (`ProcessPlacementRepository.find`,
  a new read-only lookup), and everything else — an expression key, an unplaced key (e.g. a child
  process, whose key is `parent:<id>` and never placed), or no placement store — falls through to the
  broadcast that exists today. Routing only filters; the receiving shard still runs the normal
  correlation, so a wrong guess costs a query or a broadcast, never a lost message. Metrics count
  messages by route and correlation queries per shard. The shared subscription table
  (`message_subscription`) and the router's layer-2 lookup for expression/unplaced keys are in place
  but **not yet populated** — the projection that fills them from waiting steps, and the residual
  per-shard Bloom filter, come next; until then those keys fall through to broadcast, unchanged.
- **Sharded message routing (phase 2): the subscription table is now populated, so layer-2 routing is
  live.** A `WAIT_FOR_MESSAGE` step emits a `MessageSubscriptionChanged` when it starts to wait (with
  the resolved correlation key) and again when it reaches any terminal status; an embedded projection
  (`MessageSubscriptionProjectionHandler`) stamps its own shard id onto the row and writes it to the
  shared routing database (the same datasource as the placement store, wired only when
  `workflow.sharding.placement.datasource.url` is set). The router's layer-2 lookup now resolves an
  expression key — or a business key the placement store does not own (e.g. a child process) — to the
  exact shard(s) whose step is waiting, and sends the message only there; all waiters are projected
  (business key and expression alike), so a message with several waiters across shards reaches each.
  Keyed by step execution, so a redelivered start upserts and a stop deletes idempotently; a stale row
  never loses a message, since the receiving shard still runs the normal correlation and an
  unresolved key still falls through to broadcast. Where no shared routing database is configured
  (a single-database engine) the projection is a no-op.
- **Sharded message routing (phase 3): a per-shard filter drops broadcast messages a shard cannot
  possibly correlate, without a query.** Behind `workflow.sharding.message-routing.filter.enabled`
  (default false). A residual message still reaches every shard by broadcast; each now checks an
  in-memory Bloom filter over the `(messageName, correlationKey)` pairs it has a step waiting for, and
  where the filter rules the pair out the shard drops the message instead of running the correlation
  query — cutting the S×M broadcast cost to roughly the shards that can actually match. The filter is
  shared-nothing (no placement store, no subscription table), so it helps even with layers 1–2 off. It
  is fed as steps start waiting and rebuilt wholesale from the authoritative waiting set at startup and
  every 30s (`WaitingMessageFilterRebuilder`, on a daemon thread that does not hold up boot or need the
  database to be up); the rebuild is what sheds pairs of steps that have stopped waiting. No false
  negatives by construction — a pair a step is waiting for is always present, and while disabled or not
  yet populated the filter says "maybe" so every message runs the query exactly as before; the only
  drop window (a step that just started waiting, not yet added) is the case the engine already handles
  by at-least-once redelivery. A `queries.skipped` counter meters the queries saved.
- **Sharded message routing (phase 4): the scaling is measured across all three layers, and the
  benchmark gained a message workload.** `MessageRoutingScalingBenchmarkTest` now drives real messages
  through the real router, placement store, subscription table and Bloom filter (on H2) and records
  the correlation queries each shard runs: for M = 100,000 messages the busiest shard is **M / S** —
  ~50k at 2 shards, ~25k at 4, ~12.5k at 8 — for business keys (layer 1), expression keys (layer 2),
  and pure broadcast filtered on the receiving side (layer 3), against a flat **M per shard** without
  routing. The filter recovers M/S with no shared store at all, at a false-positive cost of 24 extra
  queries in 100,000 (0.02%) at this load. The `workflow-benchmark` harness gained a
  `bench.workload=message` mode (an action → `WAIT_FOR_MESSAGE` → action definition, a driver that
  resumes each process by its business key over the shared `messages` topic) for the wall-clock
  transitions/s run on a multi-node sharded cluster. Results are in `guides/performance.md`.
- **Sharded message routing: a chaos test proves the message path loses nothing across a broker
  outage.** `Dist21` (real PostgreSQL + Kafka) drives 20 processes to a `WAIT_FOR_MESSAGE`, stops the
  broker, publishes each resume into the dead broker, and confirms nothing advances while it is down;
  when the broker returns all 20 correlate their resume and complete, the outbox drains to zero, and
  nothing is dead-lettered — with the per-shard filter on the correlation path, the end-to-end evidence
  that it drops no message it should have kept. Results in `guides/reliability.md`.
- **Sharded message routing: a chaos test proves the message path loses nothing across a broker outage
  on genuinely separate shards.** `Dist22` runs two full engines, each with its own database and its own
  `upstream`/`outbox` topics, sharing the one `messages` topic every shard consumes. Twelve processes are
  split across the shards and parked on a `WAIT_FOR_MESSAGE`; the broker is stopped; each resume is
  broadcast onto the shared topic; and when the broker returns both shards receive every resume, each
  completes exactly its own six, both outboxes drain to zero, and nothing is dead-lettered — the
  cross-shard fan-out, the per-shard filter ruling out the keys a shard does not hold, and recovery of
  the message path, shown to survive an outage. `DistInfra` gained per-shard database/topic helpers for
  it. Results in `guides/reliability.md`.

## [2.17.1] - 2026-09-20

<!-- 2.17.0 was tagged but never published (a transient Central 429, then a release-config fix);
     2.17.1 is the first published cut of this work. -->

### Added
- **UI: a Tasks view and one-click worker projects.** The engine UI gained a read-only **Tasks**
  view (in the full and admin menus) listing every task contract version, its group and topic, how
  many workflow definitions use it, and links to download a ready-to-build worker project. A plain
  HTTP endpoint (`/eventconductor/tasks/{group}/module.zip` and `…/service.zip`) serves the zip —
  the generated project skeleton (from `worker-codegen`, the same generator the Maven goal and IDE
  use) bundled with the group's `.ectask` contracts, so the download builds on its own — and the
  view shows the Maven dependency snippet for adding the module to an existing service.
- **Task worker code generation: a `.ectask` contract becomes the Java you implement against, and a
  whole project is just a parent and a few properties.** A new pure module `worker-codegen` (the
  single source the Maven goal, the IDE and the UI share — contracts and a little configuration in,
  files out, deterministically) turns each contract version into an `Input` and `Output` record with
  the attributes mapped to Java types (string→String, integer→Long, number→BigDecimal,
  boolean→Boolean, date→LocalDate, datetime→LocalDateTime, object→JsonNode, array→List; an attribute
  whose name is not a Java identifier keeps its wire name via `@JsonProperty`), a `<Id>V<n>Task`
  interface that specialises worker-api's `TaskHandler` with a nested `TaskFailure` subclass per
  declared error, and — one per `group` — an `@AutoConfiguration` that binds each implemented handler
  into a `TaskRegistration` bean, gated by `eventconductor.tasks.<id>.enabled` (a task declared but
  not implemented fails startup naming the interface, unless disabled). The version is part of every
  generated type name so a contract's versions coexist, and the generated `AutoConfiguration.imports`
  is written to a generated resources root so the registrations are found without component-scanning.
  For a standalone service it also emits the `@SpringBootApplication` class. The `workflow-maven-plugin`
  goal `generate-worker-sources` (bound to `generate-sources`) resolves the contracts from a versioned
  Maven artifact (`definitions`, the reproducible default), a git checkout pinned to a tag or commit
  (`repository`/`ref`; a branch is refused unless `allowBranch`), or the project's own
  `src/main/resources/tasks`, selects them by `group` or `tasks`, and writes to `generated-sources`.
  Two parents carry all the build logic (decisions 14/15): `task-module-parent` for a library added
  to an existing service, `task-service-parent` for a runnable Kafka service (Actuator, image build,
  `KAFKA_BROKERS`/group defaults) — a generated project is then only a `pom` with parent, coordinates
  and `ec.*` properties, plus a README generated from the contract. An in-repo example
  (`examples/greetings-tasks`) is exactly that pom and one handler, and it builds end to end. A
  developer now writes only the handler.
- **Docs: the task contract format and the worker protocol are documented for other-language
  generators (decision 17).** A new reference page (`reference/task-contracts.md`) specifies the
  `.ectask` fields, the attribute→JSON→Java type mapping, and the three-event wire protocol
  (`TaskExecutionRequested`, `TaskCancellationRequested`, `TaskStatusChanged`) with its at-least-once
  reply contract; `reference/maven-plugin.md` documents the `generate-worker-sources` goal; and
  `guides/workers.md` now leads with the generated flow, keeping `WorkerReply`/`EmbeddedTaskExecutor`
  as the documented low-level protocol beneath it.
- **IDE actions scaffold a worker from a task contract.** Both IDE plugins gained, on a `.ectask`,
  three actions: **Create task module** and **Create task service** (generate a `<group>-tasks` /
  `<group>-service` project — a `pom` inheriting the right parent, the contract, and for a service
  the `application.yaml`/`.gitignore`), and **Add task dependency** (insert a dependency on the
  `<group>-tasks` module into the nearest `pom.xml`). The IntelliJ plugin reuses `worker-codegen`
  directly (decision 16: one source of templates), resolving it from the local Maven build; the
  VS Code plugin mirrors the same output in TypeScript.
- **Worker runtime: implement a `TaskHandler` and a library speaks the engine's protocol for you,
  the same handler in Kafka and embedded mode.** Three modules split the concern: `worker-api` is
  the broker-free core a developer (and the generator) codes against — `TaskHandler<I,O>`,
  `TaskContext`, `TaskFailure` (a declared business error), `TaskRegistration`, and a `TaskDispatcher`
  that resolves the handler by the dispatched `taskId` (falling back to `stepId`), binds the process
  `Variable`s to the handler's typed input and its output back to variables with Jackson, checks
  cancellation before starting and before replying, and maps the outcome (return → completed,
  `TaskFailure` → failed with its code, anything else → failed with the message, so the engine
  retries per the step's `retries`). `worker-kafka` binds the `consumeWorkerEvent` function to the
  task topic and answers over the `upstream` topic via `WorkerReply` — its `EnvironmentPostProcessor`
  adds `consumeWorkerEvent` to `spring.cloud.function.definition` without dropping an application's
  own functions; a broker that refuses the reply after its retries leaves the offset uncommitted so
  the task is redelivered. `worker-embedded` supplies the engine's `EmbeddedTaskExecutor` and calls
  `UpdateStepExecutionUseCase` back directly, in `afterCommit` when a transaction is open. A reply is
  transaction-aware and worker-api never drags Spring Cloud Stream onto a handler's classpath. This
  is the runtime the task contracts are for; the code generator that turns a `.ectask` into the
  typed interfaces and registration comes next.
- **Task contracts: an ACTION step can declare the task it runs, so worker types can be generated
  from it.** A contract lives in a `.ectask` file under `definitions/tasks/` — `id`, `version`,
  `group`, `topic`, `description`, `input`, `output`, `errors` (see
  `urn:eventconductor:task-contract-schema:1`) — and a step references it with `task: <id>` or
  `task: <id>@<version>`. Contracts are **versioned**: several versions of one id coexist, so an
  in-flight process keeps the version it was pinned to while new definitions pick up the latest. On
  import the engine pins a bare `task: <id>` to `<id>@<latest>` (an explicit version is left as
  written) and defaults the step's topic from the contract, so a definition never changes contract
  without an edit; the pinned `<id>@<version>` is dispatched to the worker as the taskId.
  Contracts are imported from the classpath, from directories (`tasks.directory-import`) and from
  git (`tasks.git-import`) alongside workflows, forms and rules — ahead of workflows so references
  resolve; there is no pruning, because a contract a process still depends on must not disappear.
  The `workflow-maven-plugin` gained a `validateTasks` goal (schema, one group per id, unique
  `id@version`, and every referenced task exists), and the IDE plugins recognise `.ectask`. This is
  the contract-and-engine groundwork; the worker runtime and code generator come next.
- **Serialization locks: a definition can now make processes that touch the same entity run one at a
  time.** Two shapes, both keyed by a JEXL expression over the process variables (e.g. `bookingId`):
  - **Step-level critical section** — `LOCK` / `UNLOCK` steps carrying a `lockName` + `lockKey`.
    Only the stretch between them is serialized, so the lock is not held across long worker
    round-trips outside the section.
  - **Process-level** — a definition-level `processLock: { name, key }`. The whole instance is
    serialized against other instances resolving to the same key; a second instance makes no
    progress until the first finishes.

  Whoever cannot take the lock is queued and admitted in **arrival order (FIFO)**; a parked step sits
  in the new `WAITING_ON_LOCK` status (the process stays running, neither completing nor erroring
  around it). Locks are created on the fly, coordinate across pods through the database (a
  `SELECT … FOR UPDATE` on the held-lock row, no `ON CONFLICT`/`SKIP LOCKED`, portable across H2 /
  PostgreSQL / MariaDB), and are released by the `UNLOCK` step, on the process reaching a terminal
  state, or — the crash backstop — by a lease reaper (`workflow.lock.lease-ms`, default 15 min;
  scan `workflow.lock.lease-scan-interval-ms`, default 60 s). New tables `process_lock` /
  `process_lock_waiter` (`V29`). The graph draws `LOCK`/`UNLOCK` with a padlock glyph and a parked
  step with a distinct slate "waiting on a lock" border; the `.ec` schema and the IDE plugins gained
  the new step types and the `processLock` attribute. Wait order under identical `enqueued_at` ticks
  is not yet a strict FIFO tie-break (a monotonic sequence column is the hardening).

### Changed
- **`sample-worker` migrated to the generated runtime.** The canonical copyable worker no longer
  hand-wires a Spring Cloud Stream consumer: it declares `greet.ectask`, depends on `worker-kafka`,
  and its whole implementation is a `@Component` handler of the generated `GreetV1Task` interface.
  The hand-written consumer and its cancellation test are gone — that behaviour now lives in, and is
  tested in, `worker-kafka`.

<!--
  Next steps outside this repo (task-contract workers), noted per the plan:
  - ec-definitions: publish the versioned definitions zip so services resolve contracts by artifact.
  - ec-demo1: migrate the booking worker to a `booking-tasks` module, implemented in the `booking`
    service alongside its CRUD and MCP tools.
-->

## [2.16.5] - 2026-09-19

### Fixed
- **The Status filter now SHOWS as applied after a reload.** Opening the process listing by URL
  (`/workflow/processes?status=PAUSED,COMPLETED`) filtered correctly but the filter bar showed no
  chip — the filter looked unset. Fixed upstream in Mateu `3.0-alpha.340` (#502): the server's
  search-response re-render pushed a fresh state without the filters, so the bar lost them (the
  server kept filtering, reading them off the query); the URL's filters — the source of truth — are
  now re-applied on every re-render.

### Internal
- **Mateu 3.0-alpha.337 → 3.0-alpha.340.** Carries the filter-chip fix above and the changes since.

## [2.16.4] - 2026-09-13

### Fixed
- **The multi-select Status filter (2.16.3) actually works now.** 2.16.3 made the process listing's
  Status filter multi-valued, but applying it threw `ClassCastException: LinkedHashSet cannot be cast
  to List` and every search on the listing failed — a Mateu bug: its reflection coercer assumed a
  collection filter value was always a `List` and produced an `ArrayList`, so a `Set<enum>` filter
  field could neither be read nor built. Fixed upstream in Mateu `3.0-alpha.336` (#490) and picked up
  here. `?status=PAUSED,COMPLETED` now filters by both.

### Internal
- **Mateu 3.0-alpha.333 → 3.0-alpha.336.** Carries the coercer fix above, plus the embedded
  micro-frontend/background-trigger and GA-prep changes accumulated since.

## [2.16.3] - 2026-09-13

### Changed
- **The process listing's Status filter is now multi-select.** It was single-valued, so a link like
  `/workflow/processes?status=PAUSED,COMPLETED` silently returned the *unfiltered* list (a
  comma-joined value can't coerce to one enum, so it was dropped). Status is now a
  `Set<ProcessStatus>` end to end — the filter renders as a multi-select, the URL restores several
  values, and the store applies them as SQL `IN` (`ProcessFilters`, `ProcessListingFilter`,
  `ProcessEntityRepository` `p.status in :statuses`, the in-memory `ProcessRepository`, and the
  component-state parse in `SimpleProcessCrudAdapter`). One status still works; none narrows nothing.

## [2.16.2] - 2026-09-13

### Fixed
- **Embedded micro-frontends no longer flicker (reload + dim) on a shell re-render.** Behind a
  federated shell (the demo consoles), opening a screen showed a brief "the page is reloading"
  effect: content that had already painted got re-loaded with the loading veil on. Fixed upstream in
  Mateu (`3.0-alpha.333`, #483): an embedded `<mateu-ux>` was given a fresh `nanoid()` id on every
  render, so each shell re-render re-loaded its route; the id is now derived deterministically from
  what the micro-frontend points at, so a re-render reuses the same element instead of remounting.
  Verified A/B upstream against a live federated shell.

### Internal
- **Mateu 3.0-alpha.331 → 3.0-alpha.333.** Also carries a fix for a removed search/filter chip
  reappearing on a self-refreshing page (`3.0-alpha.332`, #482).

## [2.16.1] - 2026-09-12

### Fixed
- **Removing a filter chip removes it.** In a listing, clicking a filter chip's ✕ cleared the
  filtering from the results but left the chip on the bar, so the listing looked filtered when it was
  not. Fixed upstream in Mateu (`3.0-alpha.331`): the component's "keep edited field" defence used to
  restore a field from the value it held *before* the parent's re-bind, which for a **cleared** field
  is the stale pre-clear value — resurrecting what the user had just removed. It now restores the
  element's own last-committed value, so a clear stays cleared. Covered end-to-end by a new browser
  journey.

### Internal
- **Mateu 3.0-alpha.314 → 3.0-alpha.331.** Carries the fix above and the changes accumulated since.
  One migration: `@Route` folded into `@UI` (parameterized routes are `@UI("/x/:id")`).

## [2.16.0] - 2026-09-12

### Added
- **Cancelled and timed-out steps are badged on the graph.** Completed steps show a green check and
  errored ones a red cross in the bottom-right corner; cancelled steps now get a grey no-entry badge
  and timed-out steps an amber clock, so each terminal state reads at a glance. `TIMEOUT` gets its
  own overlay token (it was folded into `ERROR`), its own amber tint and tooltip chip — a step that
  ran out of time is not the same as one that failed.
- **The stopped/waiting heatmap toggle is always available in the definition view.** It used to
  appear only once some process was live or stopped, because it was gated on the heat overlay having
  data — backwards, since an operator turns it on precisely to look for stalls. With no data it just
  tints nothing.

### Changed
- **Leaner listings.** The overrides listing shows what identifies a rule, and listing columns were
  trimmed to what an operator scans.

### Internal
- Dependency bumps: grpc 1.84, protobuf-java, several Maven plugins, the Temurin base images, and a
  handful of npm/doc packages (js-yaml, Starlight).

## [2.15.0] - 2026-09-09

### Added
- **Filter the process listing by business key.** The listing could be narrowed by definition,
  status and creation dates, and the search box matched a process's name or business key together —
  but there was no way to narrow to the business key alone, the identifier an operator most often
  has in hand (an order number, a booking reference). A new **Business key** filter matches it, and
  it alone, as a case-insensitive substring, wired through both the in-memory store and the
  pushed-down JPA query.
- **Copy a process's state to the clipboard.** A **Copy state** action on the process detail
  serialises the process — identity, status, variables, steps and the message/error log — to JSON
  and copies it, with a "copied" toast, so it can be pasted into a ticket or a chat instead of
  screenshotting a screen a paste cannot carry.

### Fixed
- **The step's hover card on the diagram can be reached and scrolled.** In the monitoring view,
  hovering a step shows a card with its variables; when there were many, the card gave them a
  scrollbar that could never be reached — moving the pointer toward the card left the node and
  closed it, and the card itself was pointer-transparent. The card is now hoverable, with a short
  grace period bridging the 8px gap from the node to the card, so a long variable list can be read.
- **Starting a process from the browser works instead of throwing.** *Processes → New → Create*
  answered with an `UnsupportedOperationException`: a Crud renders its own Create submit for a
  creation form, and that submit fires the reserved `create` action, routed to a `create()` that
  only threw — the form's own action was never the button that submitted. Create now assembles the
  process from the submitted form and navigates to its detail. Covered by a new browser journey.

### Internal
- **De-flaked `TestWorkerJourneyTest`.** Dropped a pointless row click that raced the render.

## [2.14.1] - 2026-09-05

### Changed
- **Mateu bumped to `3.0-alpha.314`.** A dependency-only patch: every module's `mateu.version`
  — which had drifted apart at `.312` / `.309` / `.304` / `.288` — is unified on the latest
  published `3.0-alpha.314`. No engine behaviour changes; consumers that embed the workflow-admin
  or forms UI pick up the newer Mateu transitively.

### Internal
- **`mvnw.cmd` line endings renormalized.** The four `apps/*/mvnw.cmd` were stored with CRLF while
  `.gitattributes` declares `*.cmd text eol=crlf` (LF in-repo, CRLF on checkout), so git reported
  them as perpetually modified. Renormalized to the canonical form — an EOL-only change, no content
  difference, and Windows checkouts still get CRLF.

## [2.14.0] - 2026-09-04

### Added
- **The diagram remembers where you put its nodes.** A workflow's graph was laid out
  automatically every time anyone opened it; you could drag the nodes, and the drag went nowhere.
  Definitions now carry a `layout` — step id to `{x, y}` — written by the graph editor as you drag
  and read by everything that draws the graph, so the arrangement you made in the IDE is the one the
  console shows too. Absent means the automatic layout, so no existing file changes. Arranging is
  all or nothing (a partial layout would let the auto-layout drop the remaining steps on top of the
  ones you placed), it survives rewiring, "Re-layout" undoes it, and moving a node does not mint a
  new definition version. New nullable `layout_json` column (`V28`).
- **Cancel several processes at once.** The process listing already applied *Retry from failure* and
  *Restart from the beginning* to a selection; cancel was still one process per visit to a detail
  page. Asks before it runs, and each process is addressed by its own id so the request reaches the
  pod that owns it.
- **`started` and `finished` on the process detail's step list.** The status said a step was RUNNING
  and not since when, which is the whole question when deciding whether to wait or intervene — and
  on a finished process nothing on the row said which step took the time.

### Changed
- **A step that is working looks like it is working.** RUNNING and PENDING steps now carry a border
  of travelling dashes — running briskly, pending crawling — so a live process reads as live without
  comparing it against the previous refresh. The opacity pulse that faded a running node's whole
  content is gone; it took the title and id with it. `prefers-reduced-motion` stops the motion and
  keeps the distinction.
- **PENDING steps are no longer drawn as faintly as unreached ones.** A PENDING step has a step
  execution — the engine has scheduled it and a worker is about to take it — and at 30% opacity it
  looked the same as a step the run may never arrive at.
- **The operations consoles offer what an operator can act on.** *Steps* leaves
  `WorkflowOperationsMenu` (a step execution is diagnosis of the engine, and the process detail
  already lists the steps of the process in front of you), *Tasks v2* leaves `FormsOperationsMenu`,
  and the Forms detail loses its *Graph editor* button — a form definition is imported from git, so
  editing one on screen produces a form the next import silently replaces. `WorkflowMenu` and
  `FormsMenu` still carry all of it, so an application embedding the engine whole is unaffected and
  every route still resolves.

### Fixed
- **An END is reached by the first branch, not joined from all of them.** Eligibility ANDs a step's
  incoming links unless it is a JOIN declared XOR, so an END drawn with two exclusive routes into it
  — confirm if the payment arrived, cancel if it did not — waited for both, and one of them can
  never complete. Processes sat RUNNING at 60% forever, waiting for something that cannot happen.
  An END is not a join: it now takes the first satisfied link, as XOR does. The rest of the
  behaviour was already there — the untaken branch was already cancelled.

## [2.13.3] - 2026-09-03

### Fixed
- **The process detail drew the definition the engine holds today, not the one the process is
  actually running.** A definition is editable, and an instance that started before an edit keeps
  running the version it started with: the engine never re-reads the definition, because every step
  execution carries its own frozen `stepJson` and the process carries a `workflowDefinitionJson`
  snapshot of its own. That snapshot was written at creation and read by nobody — the diagram was
  built from `WorkflowDefinitionRepository.findById(...)` instead.

  So the screen painted a process that does not exist. Steps added since the instance started
  appeared as nodes that never ran; steps removed since vanished from under the executions that did
  run; a rewired precondition drew edges the instance never followed. Deleting a definition erased
  the diagram of every finished process that had used it. The diagram now comes from the process's
  own snapshot, and falls back to the stored definition only for a process that carries none.

- **Analytics did not show compensated processes.** The aggregation had them all along — it groups
  by status without filtering — but the report only ever painted COMPLETED, ERROR, CANCELLED and
  PENDING+RUNNING. A rolled-back saga was counted in "Instances" and shown in no column and no KPI,
  and so were `COMPENSATION_FAILED` and `PAUSED`. A definition whose instances had all compensated
  showed a row of instances with nothing under them.

  The report now accounts for every instance it counts: a **Compensated** KPI and column,
  a **Rollback failed** column (and a KPI when there is one — it is rare, and it is the outcome an
  operator must not miss), and PAUSED folded into "Active", which is everything not yet terminal.
  A test holds the columns to summing to the instance count.

- The workflow home's "completed processes" KPI counted every terminal status except
  `COMPENSATION_FAILED`, so a partially rolled-back saga counted as neither active nor finished.

### Security
- **`projector-standalone-app` was the one app of five that did not repeat the Tomcat security
  override**, so its image shipped the Boot BOM's `tomcat-embed-core` 11.0.24 and three CRITICAL
  CVEs (CVE-2026-65182, CVE-2026-65905, CVE-2026-68525; all fixed in 11.0.25). The release gate
  requires *every* image to be clean before *any* is pushed, so this one image is why the 2.13.2
  release published its artifacts to Maven Central and pushed no Docker image at all — the four
  clean ones included. The app parents off `spring-boot-starter-parent`, not the EventConductor
  root, so the root pom's overrides never reached it; it now carries the same block the other four
  do, next to the Postgres override that was there for exactly this reason.

### Changed
- **Mateu 3.0-alpha.313.** Redwood-renderer work: federated menu entries route back to the pod that
  serves them, the listing-to-detail path, the Page toolbar painted twice, header action
  distribution, tabs/embedded grids/web components in forms, and the page frame no longer rendered
  as a card. This engine's console runs the Vaadin renderer, so nothing here changes what it shows;
  the bump keeps the engine current.
- `orchestrator-standalone-app` had drifted back to `3.0-alpha.309` while the root pom moved to
  312. Both are on 313 now. That module is the image a deployment runs, so a Mateu fix that stops
  at the root pom reaches everything except the place anyone looks at it — the same drift the 2.13.1
  notes called out.

## [2.13.2] - 2026-09-03

Released without a changelog entry; recorded here after the fact.

### Changed
- The form-executions listing dropped two ids an operator does not read: the step-execution id is
  hidden from the list (`@HiddenInList`, so the editor keeps it) and the process id shows its last
  segment (`…a1b2c3d4`) instead of a full UUID that pushed the useful columns off the row. Display
  only — the stored value is untouched and nothing shortened is written back.
- **Mateu 3.0-alpha.312**, for the Vaadin listing-height fix: the grid no longer collapses on the
  way into a detail.

## [2.13.1] - 2026-09-02

### Changed
- **Mateu 3.0-alpha.309.** One fix, and it is one this engine's screens were showing: a page's
  width stuck to the SESSION rather than to the screen. Entering a console by url came up
  edge-to-edge on everything, and one navigation into a detail view then capped everything after
  it.

  The renderer stamps the resolved width on its host and the stylesheets size the content column
  from it — but it stamped only where a full structure arrived, and two of the three ways content
  reaches a view carry none: the client cache seeds a structure straight onto the fragment before
  the request goes out, and a server that recognises the echoed ETag replies state-only. So a
  reload into a cached route stamped nothing at all, and the first uncached route's width stuck to
  every cached screen visited after it. The structure cache lives in `localStorage`, which is why
  it survived reloads and read as the console remembering a decision.

  Vaadin only. The Redwood renderer has its own implementation and already carried the previous
  width forward only when a fragment had no component of its own.

- **`orchestrator-standalone-app` catches up on five Mateu releases.** Its pom pinned
  `3.0-alpha.304` while the root pom had moved to 307, with nothing saying why — the override sits
  directly above a `json-schema-validator` one that IS explained, which is how it read as drift
  rather than as a decision. It matters more than the number suggests: that module is the image a
  deployment runs, so it is what serves the workflow screens, and a fix released into the root pom
  reached everything except the place anyone would look at it.

## [2.13.0] - 2026-09-01

### Changed
- **Mateu 3.0-alpha.307.** Seven fixes, five of which this engine's own UI is the reason anyone
  noticed:

  - a save flashed the value the field had **before** the edit — measured on a deployment running
    this engine, the pre-edit value on screen at t+135ms and corrected at t+234ms. A form field
    reads its value out of the component state, and the parent re-binds that state on every render
    from a copy that predates the typing; saving exposes it because saving is two round-trips.
  - a crud action pushed a url that had lost its menu prefix: `/booking/bookings/77PXQQ` → Edit →
    `/77PXQQ/edit`, which 404s on reload. All four crud navigations were affected.
  - a filtered listing asked for from a chat agent filtered on a **doubled** query string — the
    view's own route came out as the query, was round-tripped and appended to a url that already
    carried it, and `?status=CANCELLED?status=CANCELLED` parses as one parameter whose value holds
    the second copy. The chip read `Status: CANCELLED?status=CANCELLED` and matched nothing. Only a
    GENERATED navigation shows it, which is why it survived: a person filtering through the filter
    bar never round-trips the query as a route.
  - a collection field the browser sent nothing for landed null rather than empty, throwing several
    layers below the form.
  - the listing collapsed to its natural height on the way into a detail view — 554px of grid down
    to 400px for a frame, on a table about to be replaced anyway.

  Two are cosmetic: the way back out of a crud page is a chevron before its title rather than a
  labelled button, and the chat panel's input bar is no longer clipped when opened from the FAB.

- **`ProcessDetailPage` locates the way back by ACCESSIBLE NAME**, not by visible text. The chevron
  above broke 15 of the 27 UI e2e tests here, all through one locator: `awaitLoaded` waited on
  `getByText("Back to list")` to decide a detail had loaded, so every journey that opens one
  failed. Nothing about the page regressed — the control is still there and still named "Back to
  list"; the label moved to `aria-label` and `title`.

  Keying on the name is the better locator regardless: it survives the control being drawn as an
  icon, and it fails when the NAME is dropped — which is when a screen reader user actually loses
  the button, and when the old locator would have kept passing.

## [2.12.0] - 2026-09-01

### Added
- **Each engine now serves its UI in two halves, on two base URLs.** A deployment with two consoles
  — one for using the product, one for administering the platform — could not split either engine's
  menu, because a `RemoteMenu` mounts the whole menu a pod declares and nothing less. Everything an
  engine offered therefore had to live on whichever console mounted it, so workflow definitions and
  the form editor sat next to a user's task list.

  ```
  /_workflow        Processes, Steps              /_workflow-admin   Definitions, Analytics
  /_forms           Executions, Tasks, Tasks v2   /_forms-admin      Forms
  ```

  Same pod, same page beans, a second front door. Not a menu filtered by role: an engine runs with
  its own security disabled behind something that authenticates, so a menu hiding entries would be
  hiding them from a request it cannot judge. A separate path is something a gateway *can* judge,
  with the rule written in one place instead of two.

  Routes are unchanged. Mateu derives a menu entry's route from the field name, and the new
  administration homes name their menu field the same as the home they were split from, so
  `/workflow/definitions` is still `/workflow/definitions` and `/forms/forms` is still
  `/forms/forms` — only the base URL they hang from is new. Deep links, and the `[NAVIGATE:]` blocks
  a chat agent may hold, keep working.

  New: `WorkflowAdminHome`, `WorkflowAdminMenu`, `WorkflowOperationsMenu`, `FormsAdminHome`,
  `FormsAdminMenu`, `FormsOperationsMenu`.

### Changed
- **`WorkflowHome` and `FormsHome` now mount the operations half only.** An application mounting
  `/_workflow` as a remote menu sees Processes and Steps; one mounting `/_forms` sees Executions,
  Tasks and Tasks v 2. To get the other half, mount the matching `-admin` base URL as a second
  remote menu.

  **`WorkflowMenu` and `FormsMenu` are deliberately unchanged and still offer all four sections.**
  They are the navigation contract an embedding application mounts — the testbenches and the UI e2e
  suite do exactly that — and narrowing them would have taken two sections away from every embedder
  to serve one deployment's layout. An embedder that wants everything keeps getting everything.

- **The standalone orchestrator shows both halves**, as two menu groups rather than one: a
  deployment with a single console splitting its UI in two would only be hiding half of it. Its
  administration routes are `/administration/*` there, because the inherited field already holds
  the operations half. Standalone mode only — behind a shell both halves keep their `/workflow/*`
  routes.

## [2.11.2] - 2026-08-31

### Fixed
- **Navigating to the screen already on display with different filters did nothing.** A Mateu
  listing keeps its filters in the query string — `mateu-table-crud` writes them there with
  `_syncStateToUrl` and reads them back with `_initStateFromUrl` — but `mateu-ui.routeChangedListener`
  decided whether to push a history entry by comparing **paths only**. So `/workflow/processes` and
  `/workflow/processes?status=RUNNING` were the same destination: no history entry, no re-read, no
  error and no log.

  It only shows where a navigation is generated rather than clicked, because a person filters
  through the filter bar and never notices. Asking the demo console's agent to show the RUNNING
  processes filters correctly from any other screen and does nothing at all from the process list
  itself.

  Fixed upstream in Mateu 3.0-alpha.306 (miguelperezcolom/mateu#429), which this release picks up:
  the comparison is over path and query together, extracted into `nextHistoryUrl` with a test of
  its own. An identical destination still pushes nothing, so the back button does not need
  pressing twice.

## [2.11.1] - 2026-08-31

### Fixed
- **Resuming a paused process that actually had somewhere to go rolled back, and left it paused.**
  The resume saved the process (PAUSED → RUNNING), then `StepOverProcessUseCase` mapped it and ran
  a derived query for its steps. On JPA that query auto-flushes — including the version bump the
  resume had just left pending — so the object mapped a moment earlier carried a version the flush
  superseded. Saving it afterwards failed optimistic locking, the whole handler rolled back, and
  the process was still PAUSED:

  ```
  ObjectOptimisticLockingFailureException: Row was already updated or deleted by another
  transaction for entity [ProcessEntity with id '…']
    at ProcessUpdateStepExecutionUpdateUseCase.apply(…:122)
    at ResumeProcessUseCase.handle(ResumeProcessUseCase.java:78)
  ```

  Only a resume that had work to release could fail: `StepOverProcessUseCase` saves the process
  only when a transition changed it, so a resume that advanced nothing left no pending write to
  collide with and committed happily. That is the shape that kept this invisible — and it is why
  the existing pause/resume coverage never saw it: those tests run on `AbstractE2eTest`, which
  boots the engine in **memory** mode, where there is no `@Version`, no persistence context and no
  auto-flush. A JPA e2e on H2 does not reach it either. `Dist20ResumeAdvancingTest` does, on real
  PostgreSQL and real Kafka, with the resume arriving as an upstream event.

  Fixed by loading a process's steps **before** mapping the process, at both call sites — the query
  flushes first, so the aggregate is mapped at the version the flush produced. `StepExecutionRepository`
  gains `findByProcessId(String)` for exactly this; `findByProcess(Process)` stays as a default for
  callers that hold the aggregate and are not about to save it.

- **A step's on-timeout branch was laid out before the start of the flow.** The graph editor's
  layout knew two kinds of edge, the flow and the rollback pointer. An on-timeout branch was drawn
  but never handed to ELK, so a step that exists only as somebody's timeout target — it declares no
  preconditions of its own — reached the layout as a node with no edges at all. ELK puts those in
  the first layer: the timeout of a step half-way through a definition was drawn to the left of the
  START, with its line coming back across the whole diagram.

  The layout now gets one edge per `onTimeoutStepId`, carrying the same low direction priority as
  the rollback edges, so the flow stays the straight line through the middle and it is the timeout
  that bends. On `booking-fase2-grabar-reserva`, the `Cancelar RQ` that a wait step falls back to
  moves from x=12 — above and left of the START — to x=570, beside the `Cobro confirmado` it is the
  timeout of. Ships in the VS Code (0.1.16) and IntelliJ (0.1.17) plugins, which embed the same
  component the engine serves.

### Changed
- **`POST /workflow/api/messages` declares its contract rather than checking it by hand.**
  `messageName` and `correlationKey` carry `@NotBlank` and the body is `@Valid`, so the rule is
  enforced at the HTTP boundary and visible in the schema instead of living as two `isBlank` checks
  inside the method.

  What a caller sees is unchanged, which took keeping: validation runs *before* the handler, so on
  its own it would have cost the endpoint both the message that names the offending field and the
  order of its own checks — a caller with no `X-Api-Key` would have been told what was wrong with a
  body the endpoint should never have read. A blank field is still a 400 naming the field, and a
  caller without the key is still turned away with a 401 first.

- **Mateu 3.0-alpha.305.** A plain dependency bump. Verified rather than read off the release: the
  browser suite was run against it in full alongside the engine, forms and worker suites, and the
  distributed suite on real PostgreSQL and Kafka. Nothing it carries is visible here.

## [2.11.0] - 2026-08-30

### Added
- **A read model for the analytics report, so it stops scanning the raw tables.** The report answered
  its `GROUP BY`s over `process_entity` and `step_execution_entity` in full — O(rows), which no index
  can help, because an aggregate over a window has to touch every row in it. On the reference
  deployment (388k processes, 2.7M step executions, 3.8 GB) the step aggregate alone was ~1.2s in the
  database on every page load, and grew linearly with history.

  It is answered from daily rollups now, opt-in behind `workflow.analytics.rollup=true` and jpa-only.
  A projector folds each immutable fact — a process created, a process finished, a step finished —
  exactly once behind a `(timestamp, id)` cursor, so it never re-scans history; the first run drains
  it as an implicit backfill. What is still in flight is counted live and merged at read time.
  Durations carry a mergeable histogram so a p95 can be read from summed buckets — the one figure
  that is not additive. Exact on counts, throughput, sample counts, totals and averages; the p95 is
  approximate (never below the true value, at most a bucket over) and the window is day-aligned. It
  plugs in behind the existing aggregate seam, so the memory-vs-jpa selection and its equivalence test
  are untouched. See `modules/workflow-engine/ANALYTICS-READ-MODEL.md`.

- **The test worker seeds an editable override the first time it meets a task.** The overrides table
  was write-only from the UI: a canned reply existed only if someone typed it in from nothing, which
  meant knowing the step ids up front. Now a task that resolves to the built-in default — no
  `TEST_CONFIG`, no override already matching — leaves a `TaskOverride` behind, keyed by workflow
  definition and step, copied from the default scenario and born enabled so it changes nothing until
  edited. Run a workflow, then open Overrides and retouch the ones that matter; the next run picks
  them up. Idempotent per signature, and seeding never fails a task.

## [2.10.0] - 2026-08-28

### Added
- **A workflow can say who may start it, and a form can say who may do its work.** Both declarations
  existed on the workflow side and neither was ever read: `requiredScopes`/`requiredRoles` parsed on a
  definition and on a step, `FlowAuthorizationService` evaluated them, `AuthorizationContext`
  described the snapshot it would evaluate against — and nothing called any of it. The property its
  own javadoc named, `workflow.security.flow-authorization.enabled`, did not exist. What shipped was a
  design with no enforcement, which reads from the outside exactly like a feature.

  It is enforced now, at two points and from two declarations:

  - **The workflow** decides who may *start* a process, checked in `CreateProcessUseCase` — one place
    rather than at each of the four doors (the page, an upstream record, an MCP call, cron), because a
    rule enforced in four places holds in three of them once a fifth door is added. What the engine
    starts for itself is not judged against a caller: cron says so with `AuthorizationContext.SYSTEM`
    and a PROCESS step by naming its parent step execution, since re-judging either would mean a
    scheduled definition could never run and a modelled child could never be spawned.
  - **The form** decides who may *see, claim and complete* a task, checked in all three places. The
    listing is narrowed in the query — filtering after it would turn a page of fifty into a short
    list — but the listing is a convenience and not the boundary: a task id travels in a URL, a log
    line, a pasted link, so claim and complete refuse on their own account.

  On the form rather than on the step, deliberately: this is a property of the work, not of the flow.
  The same "approve a refund" form is for the same people whichever workflow routes a task to it, so
  declaring it once is also what stops it drifting between the definitions that use the form.

  **Who the caller is** is a per-deployment question, so it is a port — `CallerResolver` — with a
  default that reads whichever of the two real sources is present: an application that authenticated
  the caller itself (Spring Security, which covers the standalone apps' HTTP Basic and any resource
  server) or a gateway that validated a token and forwarded it (opt-in, `trust-forwarded-token`,
  because reading an unverified token where nothing verified it is not weak authorization but none).
  Verified beats asserted, so the opt-in cannot quietly override a real login. A deployment that knows
  better defines its own bean.

  Requires-all and fail-closed throughout: a caller nobody could identify holds nothing, so anything
  required refuses them — which makes a misconfigured identity a locked door rather than an open one.

- `workflow.security.flow-authorization.enabled` (default `false`),
  `workflow.security.trust-forwarded-token` (default `false`), and
  `workflow.security.claims.subject` / `.scopes` / `.roles` for the claim names to read.
- `requiredScopes` / `requiredRoles` on a **form** definition, in the JSON schema and in the editor.

### Changed
- `FlowAuthorizationService` and its denial moved to `io.mateu.workflow.security` in `shared`, and the
  evaluation is now static. Both engines ask the same question and the answer has to be the same one;
  two copies of a rule like this drift.

### Fixed
- **The outbox relay backs off when the broker refuses, instead of retrying at the rate the pod is
  writing.** A send that the broker rejects is caught per message inside the drain — it never throws
  out of it — so the row stays `Pending` and the pass simply settles nothing. The outer loop then
  waited on `OutboxSignal`, which every commit raises; a commit is not news about the broker, so the
  relay went straight back at it. Under load with the broker down the retry cadence was the *write*
  cadence, not any configured interval: a connection attempt and an error line per message per pass.
  On a deployment polling at 50 ms that is a hot loop.

  A pass that claims rows and settles none of them is now paced by an exponential backoff that
  deliberately ignores the signal while it waits — honouring it is precisely what defeated the
  backoff. Recovery is immediate: the first pass that settles anything puts the wait back to the
  base.

  What is **not** a stall, and this is most of the correctness: an empty outbox (the healthy, common
  case — pacing it down would make an idle engine take seconds to relay the next message anyone
  wrote); a pass that settled some of what it claimed (a poisoned row is parked as `Error`, not
  retried, and must not slow the rest); and a relay that could not take the relay gate, which the
  chaos tests hold exclusively to freeze every relay at once.

  | property | default | |
  |---|---|---|
  | `workflow.outbox.relay-backoff-base-ms` | `100` | wait after the first stalled pass |
  | `workflow.outbox.relay-backoff-max-ms` | `5000` | the cap |
  | `workflow.outbox.relay-backoff-jitter` | `0.2` | ±20 %, so a fleet that stalled on one outage does not come back on one tick |

  The cap is seconds rather than a minute because nothing is relayed while the relay waits: it is
  also how long the engine stays quiet after the broker comes back, and steps here are paced in tens
  of milliseconds.

  New counter `eventconductor.outbox.relay.stalled`. It exists because the fix removes the symptom:
  the error flood *was* the signal that an outage was happening, and backing off would otherwise
  have removed the evidence along with the noise. Anything above zero means committed messages are
  not reaching the broker.

- `OutboxRelay` now stops on context shutdown (`@PreDestroy`). Its thread is a daemon, so it never
  held the JVM open, but it kept claiming rows and publishing while everything it depends on was
  being closed.

### Upgrading
- Nothing changes until `workflow.security.flow-authorization.enabled` is set. With it on, a
  definition or form that declares requirements refuses callers who do not hold them — including
  callers the deployment cannot identify at all, and including the MCP tools, which act with no
  identity unless given one through a custom `CallerResolver`.
- A step's `requiredScopes`/`requiredRoles` still parse and still do nothing. Enforcing them means
  checking when the step runs, which can be a week later on another pod, and that needs the caller's
  snapshot stored with the process — a column that does not exist yet. The javadoc now says so
  instead of implying otherwise.

### Added
- **A ceiling on what one caller may hand the engine.** Nothing asked how big anything was. The
  columns that hold variables are `TEXT` on purpose — a value cut to fit a column is worse than one
  refused, because the process then runs on data nobody sent — but that decision is about *a* large
  value and said nothing about how large. A caller could POST two hundred megabytes of JSON to the
  message API and the engine would parse it into heap, carry it through the outbox and write it to a
  row, on a thread that is also running everybody else's processes.

  `InputLimits` now draws the line between large and absurd, set where a real payload never reaches:
  a megabyte in one value (the number the forms engine already enforced, now applied to every
  channel), 500 variables per event, eight megabytes across them, and **255 for an identifier** — a
  business key, a correlation key, a message name. That last one is not about memory: it is the
  width of `process_entity.id`, `business_key` and `awaiting_correlation_key`, so without it an
  over-long key failed in the JDBC driver inside the transaction that was saving a running process,
  which is a far worse place for it than a check with a message.

  Enforced at one chokepoint — every event arriving from outside converges on
  `ProcessUpstreamEventUseCase`, which covers the `upstream` and `messages` topics, the embedded
  publisher, and therefore the REST endpoint and the MCP tools that publish through either. Events
  the engine generates for itself travel the outbox and are not re-judged, so a process that has
  legitimately grown large is not dead-lettered halfway through by a limit meant for its callers.

  **What happens to a refusal depends on which door it came through.** A Kafka record is parked on
  the dead-letter destination and the partition keeps moving — it will be exactly this size on every
  redelivery, so retrying it is a loop nobody reads. A REST caller is answered `400` with the reason
  by the controller itself, rather than `202` followed by a silent dead letter on the far side of
  the broker. A person filling in a form, and the process-creation page, are shown the message with
  what they typed still on screen.

- **A byte ceiling on the engine's own HTTP endpoints** (`workflow.rest.max-body-bytes`, default
  16 MiB). Refusing on content and refusing on size are different defences: the content check runs
  once the body has been read and parsed, so on its own it still lets a caller spend the memory
  first. `Content-Length` answers the ordinary case and the body is counted as it is read for the
  chunked one; both answer `413`. Registered on the message API and the git webhooks only — this
  ships inside a library, and a host application's own upload endpoint is not the engine's business.

- `workflow.rest.max-body-bytes` (default `16777216`), `workflow.forms.max-values`, and the
  `eventconductor.input.*` system properties: `max-identifier-length` (255), `max-value-length`
  (1048576), `max-variables` (500), `max-total-length` (8388608). `workflow.forms.max-value-length`
  now defaults to the engine-wide value rather than its own copy of it, so a value refused arriving
  over Kafka is refused arriving from a browser.

### Upgrading
- An event, message, submission or process creation carrying more than the limits above is now
  refused where it used to be accepted. The defaults are far above any real payload — a megabyte in
  a single variable still passes, and the existing tests that assert so are unchanged — but a
  deployment that genuinely sends more can raise any of them with the system properties named above
  without a rebuild.

## [2.9.0] - 2026-08-21

**A workflow could not be read as a workflow, and a workflow could be broken by a typo.** Tracing
described the code the engine was running rather than the process it was running it for, so Grafana
held a scatter of two-millisecond traces with nothing saying which process any of them belonged to.
And a definition file, a form, a rule or a business key was taken largely on trust — which is how a
misspelled key ran a step with no retries, and how two workflows that start each other spawned
processes for as long as the database would take rows.

Minor rather than patch: no public API moves, but two changes refuse input that used to pass in
silence — a definition file with a misspelled key, and a form with duplicate field ids or a
submission carrying fields the form does not declare. See Upgrading under each.

### Added
- **A process is one trace, shaped like the process.** Tracing described the code the engine was
  running — a span around a dispatch, one around a relay pass, one around a step-over — and each of
  those lasts a millisecond or two inside one method on one thread. The context that would tie them
  together does not survive the outbox row and the broker record in between, so what reached the
  backend was a scatter of unrelated two-millisecond traces with nothing saying which process any of
  them belonged to.

  A span cannot describe a workflow step anyway: a step starts in the transaction that dispatched it
  and ends wherever the worker's reply lands, minutes or days later, across a broker and possibly a
  pod restart. There is no call stack to wrap. What there *is* is `startedAt` and `finishedAt` on
  the step execution row, so the trace is now **built from what the engine durably records**: when a
  process reaches a terminal status it is written out as one trace, with a span for the process and
  one for each step that ran, each covering the time that step actually took. Steps that ran one
  after another read as consecutive siblings and steps that ran together as overlapping ones — the
  shape falls out of the timestamps rather than having to be inferred from causality.

  **Which trace a process belongs to is derived from its id**, not stored and not propagated: a hash
  every pod computes identically. That is what survives a rebalance, a restart, a redelivery from
  the dead-letter queue or a `TIMER` step that waits a week — a `traceparent` in a message header is
  gone the moment the message is replayed. No migration, no new column, and no OpenTelemetry SDK
  dependency: Micrometer's own `Span.Builder` already exposes the explicit start and end timestamps
  this needs.

  The live spans — `step-over`, `dispatch-step`, `correlate-message`, `outbox relay` — are still
  emitted and now join that trace instead of each starting one of their own, which is what makes a
  process visible while it is still running, before its own span exists.

  `management.tracing.sampling.probability` governs process traces, decided from the derived trace
  id by the same arithmetic OpenTelemetry's own ratio sampler uses. Per process rather than per
  span, deliberately: the engine's spans used to take their turn at the ratio independently, so at
  10% you got a tenth of the dispatches of a tenth of the processes and never a whole process to
  read. The volume is about the same now and arrives as whole processes. Nothing to configure.

- **An adversarial test suite over every layer that takes untrusted input**, specified test by test
  in [TESTING.md](TESTING.md) §8 and summarised in [SECURITY.md](SECURITY.md). A workflow, form or
  rule file arrives from a git import, a watched directory or an editor; a business key, a variable
  or a submitted form value arrives from an upstream record, the REST message API, an MCP call or a
  browser. The bar it holds is not "the engine rejects it" but **the engine survives it**: bad input
  is either refused with a message naming what is wrong, or accepted and unable to hurt a running
  process. Hostile definitions, the JEXL sandbox, injection-shaped keys and values against a real
  database, forms, rules, the REST and webhook surface through the HTTP layer, and stored-XSS
  journeys in a real browser. Several of the tests below were written against a defect and are green
  because it was fixed.

- `workflow.max-process-depth` (default `20`) and `workflow.forms.max-value-length`
  (default `1048576`).

### Fixed
- **An over-nested guard expression unwound the orchestration thread.** A few thousand brackets
  overflow JEXL's recursive-descent parser, and `StackOverflowError` is an `Error` — it passed
  straight through every fail-closed `catch (Exception)` around a guard evaluation and took out the
  Kafka consumer or the timer scheduler, rather than failing the one step whose definition was bad.
  Expressions now clear a length and nesting ceiling before a parser sees them, and a stack overflow
  is converted into an ordinary exception so the existing fail-closed handling engages. Shared by
  the workflow guards and the rule expressions, both of which now also state their denial list — no
  loops, lambdas, instantiation or global assignment — instead of relying on `createExpression` to
  refuse them.

- **Two workflows that start each other spawned processes without limit.** `checkInvariants`
  refuses a `PROCESS` step naming its own workflow, and that is the only spelling it can refuse: a
  definition is validated alone, so A starting B starting A validates cleanly and every generation
  started the next for as long as the store would take rows. A runtime depth limit
  (`workflow.max-process-depth`) now stops it and fails the step that asked for the child over the
  line, rather than leaving it waiting for a child that will never exist.

- **A malformed decision table failed anonymously.** A table missing its inputs, outputs or rows, or
  with a row carrying fewer cells than the table has columns, surfaced as a `NullPointerException`
  or `IndexOutOfBoundsException` from inside a loop, thrown into whichever step had asked for the
  rule, with nothing in it to say which rule or which row. It now fails by name, and in the
  evaluator rather than only at import — `RestRuleSource` and `GrpcRuleSource` fetch rules that
  passed through no validator at all.

- **A completed task could be completed again**, overwriting the values it was completed with and
  sending the engine a second reply. The engine ignores a status update for a step that already
  finished, so nothing broke; what was lost was the record of what the person actually submitted.

### Changed
- **A definition file with a misspelled key no longer imports silently.** The schema says
  `additionalProperties: false`, but validation ran against the parsed record re-serialised to JSON
  — by which point Jackson had dropped every key it did not recognise, so the check was applied to a
  document that could not contain an additional property. A file saying `"retires": 3` imported
  clean and ran with no retries at all, which is the exact failure a schema exists to prevent. The
  import paths now validate the document **as written**, before it is bound.

  **Upgrading:** a definition repository carrying a typo has been running with that field ignored,
  and that file will now be refused with the offending key named. The import reports it per file and
  carries on with the rest, so one bad file does not stop a catalogue — but check the import log
  after upgrading rather than after the first workflow behaves unexpectedly. The `$schema` line the
  README and the guides tell you to add for editor completion is explicitly allowed and stays so.

- **Forms are validated on the server.** Nothing compared a submission against the form that was
  asked for, so every posted name became a process variable — a task could be completed with fields
  its form does not have, and without the fields it says are required. `required` was a client-side
  hint and nothing more. Names the form does not declare are now dropped (dropped rather than
  refused: the page's own component state legitimately carries keys that are not fields), required
  fields are enforced, and a value longer than `workflow.forms.max-value-length` is refused.

  Duplicate field ids are refused outright. JSON Schema can require each id to be present and
  non-empty, but has no way to say they must differ from one another, so nothing checked — and two
  fields answering to one id make which value a downstream step reads arbitrary.

  **Upgrading:** a form with duplicate field ids will no longer import, and a client that submits
  fields the form does not declare will find them dropped rather than turned into process
  variables. If a downstream step reads a variable that no field declares, declare the field.

## [2.8.0] - 2026-08-21

**A saturated cluster drained 148 transitions/s with nothing busy** — the broker at 0.23 of two
cores, no threads waiting on JDBC, and 28 068 processes queued behind a relay that held six rows.
It was not behind on reading its backlog; it was slow at publishing, and the queue formed in front
of it.

Minor rather than patch: `workflow.outbox.relay-concurrency` changes meaning and default. No public
API moves, but a deployment that sets it explicitly keeps that value as a ceiling and sees no
change — see Upgrading below.

### Changed
- **The outbox relay publishes a batch into the broker's requests, not one message per round trip.**
  A saturated cluster drained 148 transitions/s with the broker idle at 0.23 of two cores and 28 068
  processes queued: nothing was busy, and the outbox held six rows, so the relay was not behind on
  reading its backlog — it was slow at publishing and the queue formed in front of it.

  The ack barrier was already there. What was not was enough keys in flight to fill a broker
  request: the send pool was `relay-concurrency` **platform** threads, so the producer never held
  more than a handful of records and amortised its round trip across four instead of across the
  batch. The sends are on **virtual threads** now, and `workflow.outbox.relay-concurrency` defaults
  to `0` — one per key in the batch, bounded by `batch-size`.

  Measured on a real broker, 2 000 messages: **449 ms → 207 ms**, 4 454 → 9 662 msg/s. The relay
  transaction got *shorter*, not longer, so the claim's row locks are held for less time rather than
  more — the cost this change was expected to have does not arrive, because the batch's acks were
  already awaited together.

  **Nothing about the guarantees moves.** Sends stay synchronous, so a refusal is knowable message
  by message; within a partition key they stay strictly sequential, so per-process ordering stays
  true by construction rather than becoming a property of `max.in.flight.requests.per.connection`.
  `Dist19` asserts both and was watched failing against each shortcut.

  **Upgrading:** a deployment that sets `WORKFLOW_OUTBOX_RELAYCONCURRENCY` explicitly keeps that
  value as a ceiling and sees no change. Remove it, or set it to `0`.

### Added
- **The process listing reads the read model, so a sharded fleet lists the fleet.** It queried the
  write-side database of whichever shard served the request, so *Workflow → Processes* showed one
  shard and no others — while the guide said the read model was what let a question span shards.
  It does now: with `workflow.projection.enabled` on, the listing pages, filters and orders against
  `process_index`, in both the JPA store and the JDBC one a remote projector deployment reads
  through. Off, it uses the write side exactly as before.

  This needed the process's **name** in the index, which `ProcessStatusChanged` did not carry: the
  listing shows it and searches by it, and an index without it would have answered a different
  question depending on which store answered. The event, the row, the two stores and the shard
  backfill all carry it now; `V3__process_index_name.sql` adds the column. Rows projected earlier
  have none and fall back to the business key rather than rendering a blank — a backfill fills them
  in.

## [2.7.0] - 2026-08-21

**`/workflow/analytics` did not return.** The request thread entered the route and never logged
again; the pod missed three liveness probes and was SIGKILLed. It was never the database —
PostgreSQL did the whole join in 247 ms — it was 383 215 rows materialised on the request thread to
put about fifty on a page.

Minor rather than patch: this changes the shape of the two repository ports. Anything implementing
`ProcessRepository` or `StepExecutionRepository` outside this repository inherits the new methods
as defaults and keeps working, but the interfaces are wider than they were.

### Changed
- **Analytics is aggregated by the database instead of folded in the JVM.** `/workflow/analytics`
  did not return: the request thread entered the route and never logged again, and the pod missed
  three liveness probes and was SIGKILLed. It was never the database — PostgreSQL did the whole join
  in 247 ms — it was 383 215 rows materialised on the request thread to put about fifty on a page.
  Every field of the report is a `GROUP BY`, so the two repository ports gained aggregate methods:
  the JPA store answers them in SQL, the in-memory store folds rows exactly as before, because
  memory mode is small by construction and that is what it is for. Measured on 20 000 processes and
  100 000 step executions against real PostgreSQL: **140 ms against 646 ms** row by row, and the
  reduction now returns tens of rows rather than hundreds of thousands. The `p95` stays a measured
  sample rather than an interpolation — `percentile_disc` in SQL is the same nearest-rank rule the
  Java implementation always applied, and an equivalence test holds the two to the same numbers.

## [2.6.2] - 2026-08-21

A deployment could not write a form execution at all — eleven columns were `varchar(255)` wherever
Hibernate built the schema, because the mappings declared no length and the migrations, which said
`TEXT`, never ran there. Reported from the sagas PoC, where a saga's variables are several kilobytes
and the task never reached the person waiting for it.

Also here: the graph browser journeys that had been failing at random on unrelated branches, and a
Mateu bump.

### Changed
- **Mateu 3.0-alpha.298.** A plain dependency bump. Verified rather than read off the release: the
  browser suite was run against it in full — 25 journeys — alongside the engine, forms and worker
  suites. Nothing it carries is visible here.

### Fixed
- **The graph browser journeys failed at random, on branches that touched nothing near the graph.**
  The page object read the graph's shadow DOM without checking it was attached yet, and the retry
  loop around it propagates an exception where it would have retried a false condition. Twice in one
  afternoon, on a listings change and on a persistence change.

- **Eleven columns were `varchar(255)` wherever Hibernate built the schema, and a real deployment
  could not write a form execution at all.** Reported from the sagas PoC:

      value too long for type character varying(255)
        ... insert into form_execution_entity (..., variables, ...)

  so the task never reached the person it was waiting for and the step timed out instead.

  None of these fields declared a length, so Hibernate mapped each to `varchar(255)` — narrower than
  the migrations intended in every case, and narrower than the content in several. It only bites
  where Hibernate builds the schema rather than Flyway, which is exactly how the demo and the PoC
  run (`ddl-auto=update`, migrations off), and it was invisible from the other side: the migrations
  had said `TEXT` all along.

  | entity | column | migration said | Hibernate built |
  |---|---|---|---|
  | `FormExecutionEntity` | `variables`, `values` | `TEXT` | `varchar(255)` |
  | `FieldEntity` | `options`, `optionsSource` | `TEXT` | `varchar(255)` |
  | `FieldEntity`, `FormEntity` | `description` | `VARCHAR(1024)` | `varchar(255)` |
  | `StepEntity` | `variables` | `VARCHAR(2048)` | `varchar(255)` |
  | `StepEntity` | `precondition`, `description` | `VARCHAR(1024)` | `varchar(255)` |
  | `LogMessageEntity` | `message` | `VARCHAR(2048)` | `varchar(255)` |
  | `ResourceEntity` | `url` | `VARCHAR(1024)` | `varchar(255)` |

  Both halves now say `TEXT`, so it no longer matters which one builds the schema. The migrations
  widen the capped columns to match rather than the mappings adopting their caps: in PostgreSQL
  `varchar(n)` and `text` are the same storage and the same speed, so a length on a JSON document,
  a log message or a URL buys nothing and costs an insert that fails in production. Widening is
  metadata-only there — no table rewrite, no long lock.

### Added
- **A test for the shape of this bug, in the one form that can fail.** The obvious test — save
  several kilobytes, read them back — is worthless here: **H2 does not enforce `VARCHAR` length**,
  so it passes against a 255-character column holding 2 KB. Verified rather than assumed, by
  reverting a mapping and watching the round trip stay green while `information_schema` reported
  `len=255`. That is the same blind spot that let this ship. The tests assert the *declared width*
  instead, which H2 reports faithfully even though it will not police it, and both were checked to
  discriminate: reverting a mapping fails exactly the column reverted.

## [2.6.1] - 2026-08-20

One fix, and the page it fixes is the one 2.6.0 was cut for. Analytics stopped killing the pod in
2.6.0 and started returning 500 instead, on every PostgreSQL deployment and for every window —
reported from a real deployment within hours of the release, reproduced, and covered by a test in
the suite that has a real database.

### Fixed
- **Analytics returned 500 on PostgreSQL, for every window.** Both analytics projections bound
  their window with the usual optional-parameter shape,
  `(:createdFrom is null or p.created >= :createdFrom)`. Hibernate emits a *separate* placeholder
  per occurrence of a named parameter, so what reaches the database is
  `(? is null or pe1_0.created >= ?)` and `$1` appears nowhere except in `$1 is null` — nothing to
  infer a type from, and PostgreSQL refuses to prepare the statement: `42P18, could not determine
  data type of parameter $1`. Casting the null check gives it the type back. Because the failure is
  at prepare time it did not depend on the values, so `/workflow/analytics` was broken with a window
  set exactly as it was without one — 2.6.0 turned a page that killed the pod into a page that
  always 500s.

  It survived release because nothing exercised these two queries against PostgreSQL: the engine's
  own tests run on H2, which infers the type happily and returns rows, and the service test above
  them mocks the repositories. The regression test is `Dist15AnalyticsWindowTest`, in the suite that
  has a real database — verified to discriminate, three failures with the cast removed, all of them
  the 42P18 above.

### Documentation
- **The test worker, driven from a deployment rather than a test.** The guide stated a scenario and
  then only ever started the process from JUnit, so the half of the audience holding a running
  cluster had no route in: the orchestrator UI, the `TEST_CONFIG` variable on a
  `ProcessCreationRequested`, and the escaping that a JSON-inside-a-string demands. Two failure modes
  are now written down and told apart — an event whose own JSON is broken never becomes an event at
  all, creates no process, is not parked in the dead-letter store because conversion fails before any
  handler runs, and leaves the producer exiting 0; a broken `TEST_CONFIG` *string* inside a valid
  event fails loudly on the process instead. Also documented: this worker and the forms engine both
  bind `downstream` out of the box, so the worker answers `USER_TASK`s meant for people until the
  human steps are given a topic of their own.

## [2.6.0] - 2026-08-20

**The admin UI read every row of the write side to paint ten of them**, and on the demo deployment
that had stopped being a slow page and become an outage: opening `/workflow/analytics` killed the
orchestrator pod.

Four pages shared one habit — load the whole table through the domain aggregate, then filter, sort
and paginate in Java. A process row carries its workflow definition JSON, 8 KB on average, so ten
rows cost 315 MB out of Postgres on every keystroke. Analytics was the same habit at a worse scale:
every process, plus the entire step-execution table re-read once per workflow definition, around
2.5 GB for one page. Two real requests: 61 s abandoned by the browser, and 38 s returning HTTP 500
with the pod SIGKILLed at that moment.

Everything below was measured against 37 651 processes and 345 564 step executions, not estimated.
The listings and analytics now read projections of the columns they actually show, page in SQL, and
answer in milliseconds.

### Changed
- **Mateu 3.0-alpha.297.** A plain dependency bump. Verified rather than assumed: the browser suite
  was run against it in full — 25 journeys, including the graph readability ones — alongside the
  engine and worker suites, and nothing it carries is visible here.

The admin UI read every row of the write side to paint ten of them. Four pages, one habit: load the
whole table through the domain aggregate, then filter, sort and paginate in Java. On the demo
deployment — 37 651 processes, 345 564 step executions — that was measured, not estimated.

### Fixed
- **Analytics did not just take a minute, it took the pod down.** `/workflow/analytics` loaded every
  process and then re-read the entire `step_execution_entity` table **once per workflow definition**
  — six times, step JSON and variables included. Around 2.5 GB of row data for one page. Two real
  requests: 61.3 s, abandoned by the browser; 38.5 s, HTTP 500. The orchestrator was SIGKILLed at
  the moment of the second (`exitCode: 137`), and the gateway then returned 500 on `/workflow/steps`
  because there was nothing behind it.

  Both ports gained an analytics projection (`findAnalyticsRows`) reading the seven and six columns
  the report actually uses, and the service now takes **one** snapshot per report instead of one
  re-read per definition — step executions are indexed by process once, so per-definition work is a
  lookup rather than a scan of the whole table. The window goes into the query, and step executions
  join their process so it narrows them too.

  Every number is unchanged: nearest-rank p95, averages, per-day throughput, the bottleneck flag and
  the flow ordering of steps are all still computed in Java over the same values. Measured on the
  same data: 6.5 MB + 36.6 MB instead of 315 MB + 6 × 360 MB, and 0.25 s of database work.

### Changed
- **The process and step listings page in SQL.** `SimpleProcessCrudAdapter.search` and
  `StepExecutionsCrudAdapter.search` called `findAll()` and paged the result in Java. A process row
  carries its workflow definition JSON — 8 KB on average — so painting ten rows moved 315 MB out of
  Postgres, on every keystroke in the search box and every page turn. Measured on the demo: 6.9 s,
  7.2 s, 7.6 s of server time to return between 454 and 6 111 bytes.

  Filtering, ordering and paging now happen in the store, over a projection of the columns the table
  shows — never `workflow_definition_json`, `variables`, `log` or `step_json`. The in-memory store
  keeps the old behaviour as the port's default; only the JPA store overrides it.

  With the new indexes the unfiltered listing is an index scan of twelve buffers, 0.047 ms.

- **Paging is one contract, in one place.** The page size and number a listing reports are decided
  by the store now (`ServedPage`), so the SQL and in-memory paths cannot drift: a size of zero or
  less still means everything on one page, and a page past the end is still answered with the last
  real one. Pushed down, that last part cannot be clamped after the fact — the store has to count
  before it knows which page exists — so it counts first and then asks for the page it can serve.

- **Received tasks page in the database too.** The test worker's listing went through mateu's
  default `CrudStore.find`, which is `findAll()` paged in memory: 64 006 rows for ten, 1.6–2.2 s.
  `JpaReceivedTaskStore` now overrides it. Text search is pushed down replicating mateu's own rule
  exactly — every whitespace-separated token must appear in the row's `toString()`. The filter form
  and column criteria are deliberately **not** reimplemented: their semantics live in private
  reflection inside `CrudStore`, so those paths still delegate to the default.

- **The demo shell compresses and lets its bundle be cached.** 3.5 MB of JavaScript went out
  uncompressed, under `Cache-Control: no-store` — Spring Security's default headers applied to
  `/assets/**`, so the cache was not missing, it was forbidden. Compression is on (817 KB, 4.3×) and
  a dedicated filter chain drops only the cache-control writer for static paths, leaving every other
  security header in place. The bundle revalidates rather than expiring, because these filenames
  carry no content hash and a long `max-age` would strand browsers on an old bundle after a release;
  a second load is now six 304s and no bytes. The bootstrap HTML stays uncached.

### Added
- **Indexes for the two listings** (`V22`, `V23`): `created` and `(status, created)` on
  `process_entity`, `started_at` on `step_execution_entity`. Each is declared `DESC NULLS LAST` to
  match the queries exactly — both columns are nullable, and a plain `DESC` index in Postgres is
  `NULLS FIRST`, which would leave the planner sorting anyway.
## [2.5.1] - 2026-08-20

Mateu 3.0-alpha.296, and nothing else. It compiles clean and changes nothing observable — cut so a
deployment can pin one version rather than a version plus a note about what is not in it.

Measured rather than read off the release: the three operator journeys that wait on a view model's
`@Toolbar` actions being rendered were enabled and run against it, and the toolbar still offers two
of the five declared. They stay disabled.

### Changed
- **Mateu 3.0-alpha.296.** A plain dependency bump: it compiles clean, and nothing it carries is
  visible here. Measured rather than read off the release — the three operator journeys that wait on
  a view model's `@Toolbar` actions being rendered were enabled and run against it, and the toolbar
  still offers two of the five it declares, so they stay disabled.

## [2.5.0] - 2026-08-20

Three defects that shared a failure mode: **the system said yes and did nothing.**

Tracing was configured, enabled, and exported not a single span — 2.3.0 had fixed the missing
auto-configuration, so a `Tracer` existed and the tests written for it passed, in CI and in the
image, while no trace ever reached a collector. The endpoint was set under a property Boot 4
deprecated at level *error*, which means it is no longer bound: it reads back perfectly from the
environment, nothing consumes it, and the exporter that depends on it is never created. Spans were
built by a real tracer, handed to a real processor, and dropped.

The test worker's `memory` profile — the one the guide recommends for CI — did not start at all,
and under `jpa` it ran tasks one at a time while looking concurrent on paper. Those two are one
problem seen twice: `memory` was the configuration in which the concurrency premise held, and the
one that would not run, so there was no shape in which this worker could be driven at load.

None of the three showed up as an error anywhere. That is what the tests added with them are for: a
span exporter bean, a context that starts under the profile, and a store call slow enough that
serialising it is visible.

### Fixed
- **Tracing was configured, enabled, and exported nothing.** 2.3.0 fixed the missing
  auto-configuration, so a `Tracer` was created and the two tests written for it passed — in CI and
  in the image. No span ever reached a collector, and nothing said why.

  The endpoint was set under `management.otlp.tracing.endpoint`, which Boot 4 deprecated at level
  **error**: the property is no longer bound, and the metadata entry survives only to say so. It
  reads back perfectly from the environment, so everything looked configured. What depends on it is
  the OTLP exporter bean, which was therefore never created — spans were built by a real tracer,
  handed to a real span processor, and dropped for want of anything to export them with.

  Now set under `management.opentelemetry.tracing.export.otlp.endpoint`, in all three apps that
  trace. `OTLP_TRACING_ENDPOINT` is unchanged, so no deployment has to move.

  The test asserts the **exporter bean exists**, which is the half nobody was asserting: a `Tracer`
  without an exporter is a tracing setup that passes every check and reports nothing. Reading the
  property back would have proved only that the yaml says what the yaml says — which is exactly
  what made this look right for two releases.

- **The worker's `memory` profile did not start.** The profile is documented as the shape a CI suite
  wants — one container, no volume — and it failed on an `entityManagerFactory` it had deliberately
  removed. The stores are conditional; the Spring Data repository interfaces they wrap are not and
  cannot be, because scanning is what finds them, and the application class turned scanning on
  unconditionally. Excluding the JPA auto-configurations does not help: excluding an
  auto-configuration does not stop repository scanning. `@EnableJpaRepositories` and `@EntityScan`
  now sit on a configuration conditional on `worker.persistence=jpa`, which is what the stores
  already switch on. A context test starts the profile, which is the only size of test that could
  have caught this — every unit in the worker was fine; the assembly was not.

- **The test worker did not run tasks concurrently under `jpa`.** The consumer uses `flatMap` and
  the simulator uses `Mono.delay`, so on paper it ran many at once. The store calls are blocking,
  and they were made on the Reactor thread carrying the task — a considered trade whose premise was
  that they interleave with a `delay` and starve nothing. True of the in-memory map, false of JPA,
  where the blocking call is a database round trip on the same small pool every other task shares.
  Measured at 5,000 processes against a deployed engine: 7.7 tasks/s at 200ms of simulated work
  each — about 1.5 genuinely in flight, with the worker at 50m CPU and PostgreSQL at 106m and one
  active connection. The store calls now run on `Schedulers.boundedElastic()`. The test puts the
  delay in the store, which is where JPA puts it: 0.6s with the fix, 1.8s without.

  Together these were the whole of it — `memory` was the configuration where the premise held and
  the one that would not start, so there was no shape in which this worker could be driven at load.


## [2.4.0] - 2026-08-20

The process diagram stops lying, rules stop being the odd one out, and an extension that existed
only on paper becomes real.

**The diagram an operator was watching was frozen** as of the moment the tab opened, for the life of
the tab, while the process ran to completion behind it. Nothing looked broken — every node was still
drawn, in the state it had on opening; only the colours were a lie, which is how it survived months
of use. It had a workaround that could not be shipped, because it traded the frozen diagram for a
status badge that lied about whether an operator's pause or cancel had taken effect. Mateu
3.0-alpha.294 supplied what was missing, and the fix here is to stop writing the graph as component
metadata and let it travel as what it is: data.

**`.ecrule` was declared in two lists and read by nothing** — so since 2.3.0 a build validated a
file the engine would then not load. Green light for something that does not work is worse than
either supporting the extension or refusing it. It is supported now, in the engine and in both IDE
plugins.

The cause of that was structural, and is fixed with it: workflows and forms each have one place that
decides what a definition file is, and rules did not. They do now — which also means **rules can be
imported from a directory**, as the other two already could.

### Added
- **Rules can be imported from a directory**, as workflows and forms already could:
  `rules.directory-import.directories`. This is where the drift above came from — workflows and
  forms each have one `ImportXFromDirectoryUseCase` that decides what a definition file is, and
  their Git imports delegate to it; rules had no such place, so their Git import carried its own
  walk, its own filter and its own parser. Now they have one too, and the Git import delegates. The
  next extension is added in one place rather than three.

### Changed
- **Mateu 3.0-alpha.295.** Carries the element-interpolation support that 294 introduced, and
  compiles clean — unlike 294, which moved `RestDataSource`. Still open upstream: a view model's
  `@Toolbar` actions are not all rendered (two of five), which is why three operator journeys stay
  disabled.
- **The process diagram follows the process again.** A page that refreshes itself answers with a
  `State`, which carries values and deliberately does not resend the component tree — and an
  `Element`'s attributes are part of that tree. So the diagram an operator was watching was frozen
  as of the moment the tab opened, for the life of the tab, while the process ran to completion
  behind it. Nothing looked broken: every node was still drawn, in the state it had on opening. Only
  the colours were a lie.

  Mateu 3.0-alpha.294 added what was missing — an element's attributes and content now accept
  `${...}` expressions, evaluated against the state — so the fix here is to stop writing the graph
  into metadata. The topology and the overlay are two plain `String` fields on the view model, which
  is what makes them data, and the attributes merely say where to read them. The update is applied
  in place, so the element repaints without being rebuilt and keeps its zoom, its selection and its
  computed layout.

  It had a workaround that could not be shipped: returning the view model instead of a `State` made
  the diagram follow the process and stopped the status badge updating, so an operator got a badge
  that lied about whether their pause or cancel had taken effect. The engine shipped the frozen
  diagram rather than that, and `DiagramStaysLiveJourneyTest` sat disabled carrying both
  measurements. It is enabled and passing, and so are the two operator journeys the workaround broke.

  The topology travels this way too, not only the overlay: a DYNAMIC step injects nodes while the
  process runs, so the graph's shape changes under a page that is already open.

### Fixed
- **`.ecrule` was a ghost extension.** It was declared in the engine's shared extension list and in
  the Maven plugin's copy of that list — which 2.3.0 fixed the validator to honour — and read by
  nothing: not the rule import, not either IDE plugin. So a build validated a file the engine would
  then not load, which is worse than either supporting the extension or refusing it: it gives green
  light to something that does not work.

  Both lists even met inside one call — the rule import handed its own three-extension filter to
  `DerivedIds.declaredUnder`, whose own list has six, so an id could be derived for a file the
  filter beside it would never let through.

  `.ecrule` is now read by the rule import and registered by both IDE plugins (VS Code 0.1.14,
  IntelliJ 0.1.15) as YAML with the rule schema attached. There is no visual rule editor and this
  does not pretend otherwise — what a `.ecrule` gets is highlighting, completion and validation
  against the schema the engine validates it with.


## [2.3.0] - 2026-08-20

A minor release: the process diagram answers a question it could not answer before, and two things
that were quietly answering nothing now answer properly.

The diagram numbers its steps in the order the run actually took. A workflow's shape is not a list
of what happened in it — branches drawn side by side ran in some order, a step drawn between two
others may have run before both — so the tick said a step ran and nothing said when. And the
conditions on the lines stopped hiding the steps they apply to: shorter, whole under the pointer,
and placed clear of the nodes.

The two that answered nothing are of a kind. `eventconductor:validate` collected only three of the
six extensions the engine imports, so a repository written by the editors was walked, nothing was
found, and the build passed — a validator that validates nothing looks exactly like one with
nothing to complain about. And an END step recorded no time at all, which read as a step that never
ran wherever the record is shown by time.

Both IDE plugins are rebuilt on the current graph — **VS Code 0.1.13, IntelliJ 0.1.14** — because
each ships its own copy of the component and a rebuild is the only thing that moves it.


### Added
- **The process diagram numbers its steps.** A node now carries its place in the order the run
  actually took, bottom-left, beside the tick that says it ran at all. The shape of a workflow does
  not answer "when": branches drawn side by side ran in some order, a step drawn between two others
  may have run before both, and one drawn on the path may have been skipped. A step that has not had
  its turn carries no number, which is as much part of the reading as the numbers are.

### Changed
- **The IDE plugins ship the current graph: VS Code 0.1.13, IntelliJ 0.1.14.** Both carry their own
  copy of `workflow-graph.js`, synced from the engine at build time and not tracked, so a change to
  the component reaches them only when they are rebuilt — and the published 0.1.12 / 0.1.13 predate
  the guard chips and the step numbers. Verified by unpacking the artifacts rather than by trusting
  the sync: the marks are in the bundle inside both, and were absent from the ones before.

- **Conditions on the lines no longer hide the steps they apply to.** A guard chip is drawn over its
  edge, which is right — it belongs to the way in, not to the step. But an expression is as long as
  its author needed it to be, and drawn in full it can be wider than the nodes it sits between. Two
  things now: the chip shows the first 16 characters and expands to the whole expression under the
  pointer, and it is placed clear of the nodes and of the other chips — searched along its own line
  first, since a chip that moved along its line is still obviously that line's, and only then
  stepped perpendicular to it. Pinned by a browser test that compares the drawn boxes; without the
  search, the fixture's chip covers two nodes.

- **Mateu 3.0-alpha.294.** Creating a task override in the browser works again: the null-numeric
  hang — three nullable numeric fields rendering as `vaadin-integer-field`, a null arriving as
  `NaN`, the field clearing itself and the clear counting as a change — is fixed upstream. The
  guide's caution is gone and `NewOverrideFormJourneyTest`, written as the reproduction, is enabled
  and passing.

  `RestDataSource` grew a `ref` component in this version, so the forms task page builds it by name
  rather than by position; a positional constructor turns every such addition into a compile error
  at best and a silently shifted argument at worst.

  The **process diagram is still frozen** in a page that refreshes itself, and re-measured rather
  than assumed: an `Element`'s attributes still do not travel in a `State` update, so it is the same
  trade as on 291 and 293 — `new State(loaded)` keeps the status badge correct and the diagram
  stale, returning the view model does the opposite and fails two operator journeys on the badge.
  The disabled test carries both measurements. Same for the toolbar rendering two of a view model's
  five `@Toolbar` actions, which is why three operator journeys stay disabled.

### Fixed
- **The Maven plugin validated nothing in a repository written by the editors.** `eventconductor:validate`
  collected only `*.json`, `*.yaml` and `*.yml`, and the graph editor and both IDE plugins write
  `.ec`, `.ecform` and `.ecrule` — which the engine imports without complaint. Pointing the goal at
  a directory of them walked the tree, found no files, and passed: a validator that validates
  nothing is indistinguishable from one with nothing to complain about. Verified against the
  published 2.2.2, not only a local build. It now collects all six, and reads anything that is not
  `.json` with the YAML parser, which reads JSON too — so an `.ec` holding either parses.

- **An END step recorded no time at all.** It is completed straight from the orchestrator's end
  transition, which never went through the path that stamps `finishedAt`, so the one execution that
  by definition ran last was the one with nothing to say when — against what the field itself
  documents. It read as a step that never ran wherever the record is shown by time.

## [2.2.2] - 2026-08-19

A patch release for five defects found by running 2.2.1 in a real Kubernetes deployment, and four
of the five failed the same way: **by doing nothing, quietly**. Tracing that traced nothing because
no `Tracer` was ever created; a Prometheus endpoint that answered 404 because exposing an endpoint
is not the same as having one; a `directory` setting that relaxed binding accepted and nothing read;
and a malformed message dropped without a log line, a dead letter, or a metric. Nothing was broken
in a way that shows: each one looked exactly like a working system with nothing to do.

The fifth was the opposite — it did too much, inserting another copy of every definition file that
declared no `id`, on every import, without bound.

The lesson is in the tests rather than the fixes. Each one now has a test that fails without it,
because every one of these could return the same way it arrived: by a dependency moving, a property
being renamed, or a default changing under us, with nothing to say so.

### Fixed
- **An unreadable message was dropped in complete silence.** A record whose bytes could not be
  turned into an event — JSON that does not parse, a `type` this version does not know — never
  reached a handler, so none of the engine's handling applied to it. Spring Cloud Stream's converter
  failed, and the binder's default helper answers "do not fail" and then does nothing but re-align
  the `kafka_*` header lists. The record was dropped, the batch committed and the offset advanced:
  no log line at any level, no dead letter, no metric, lag back to zero.

  That combination is undiagnosable from outside, which is what makes it worse than the failure
  itself. A producer that sent 1,500 malformed messages saw a healthy engine that had created
  nothing — indistinguishable from messages that never arrived, so the search starts at the
  producer, then the topic, then the consumer group, and the payload is the last thing anyone looks
  at.

  Such a record is now logged at ERROR with an excerpt of the payload and the reason it could not be
  read — derived by re-reading the bytes, because the batch hook is handed no cause at all and
  "could not be converted" without saying why is most of the way back to silence. It is parked on
  the `dead-letter` topic as the original bytes, with `x-dead-letter-unreadable: true`, and counted
  by `eventconductor.events.dead.lettered`.

  It is still skipped rather than retried: bytes that cannot be parsed now cannot be parsed on
  redelivery either, so failing the batch would stall the partition for every process behind it, for
  ever. What changed is that the skip says so. DIST-14 drives it through a real broker and asserts
  both halves — the record is parked, and the records around it still finish.

- **A definition file with no `id` was duplicated on every import.** The importers gave such a file
  a fresh `UUID.randomUUID()` each time, so nothing connected the definition an import created to the
  one the previous import had created from that same file: every import inserted another copy, and
  none of them could be pruned — the code said so itself, tracking only explicit ids for pruning.
  With a git webhook wired up, every push added a copy, without bound, and nothing warned. All three
  engines did it: workflows, forms, and rules (through `SaveRuleUseCase`, which generates an id, as
  it should for a rule somebody saves in the UI and should not for a file).

  Such a file now gets an id **derived from its path** relative to the scan root —
  `sagas/onboarding.ec` becomes `sagas.onboarding`, dots rather than slashes because an id travels
  in URLs and in event payloads. The property that matters is that it is the same next time, which
  is exactly what reconciliation and pruning needed, and both now work for these files.

  Two consequences, chosen rather than incurred: **moving or renaming a file is a delete plus a
  create** (the old path is pruned, the new one arrives new), and the id is relative to the scan
  root, so changing `directory` changes the ids of files that declare none. A definition that must
  survive a move should declare an `id` — that is what declaring one is for.

  An explicit `id` still wins and a derived one never takes it: the ids a scan declares are read
  before anything is imported, because the collision is one of order — the file declaring the id may
  be walked second, and by then the derived one would already have been saved over it. A file whose
  path collides is reported as an error and skipped.

  **Upgrading:** definitions already inserted under generated UUIDs are attributable to no file, so
  the upgrade cannot clean them up. The next import creates one stable definition per file and
  leaves the old copies where they are; archive or delete them once, by hand. After that the count
  stays put.

- **Distributed tracing did nothing at all.** The orchestrator, forms and rule apps declared
  `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp`, and their yaml mapped
  `TRACING_SAMPLING` and `OTLP_TRACING_ENDPOINT` — but those are the OpenTelemetry *libraries*, and
  what creates a `Tracer` from them is Spring Boot's tracing *auto-configuration*, which Boot 4
  split out of `spring-boot-starter-actuator` into its own module. Nothing on the classpath owned
  either property, no `Tracer` bean was created, `WorkflowTracingAutoConfiguration` resolved its
  provider to nothing, and every call ran untraced.

  It failed silently in both directions, which is why it shipped: relaxed binding accepts a
  property nobody owns without complaint, and the engine's tracing bridge is designed to degrade to
  a no-op rather than refuse to start. A deployment setting `TRACING_SAMPLING=1.0` got no spans and
  no error.

  Fixed by adding `spring-boot-micrometer-tracing-opentelemetry`, which brings
  `spring-boot-micrometer-tracing` with it, so one dependency owns both properties. The existing
  names keep working — Boot 4 also offers `management.opentelemetry.tracing.export.otlp.endpoint`,
  but `management.otlp.tracing.endpoint` is still bound, so no deployment has to change. Each of the
  three apps has a test asserting an OpenTelemetry-backed `Tracer` is really there, because nothing
  would have caught its return.

- **The worker and projector answered 404 on `/actuator/prometheus`.** Both list `prometheus` in
  `management.endpoints.web.exposure.include` and neither declared `micrometer-registry-prometheus`.
  Exposure is a permission, not a creation: with no registry on the classpath the endpoint does not
  exist, and naming one you have no implementation for is accepted in silence.

  Anything scraping those pods had a target that was permanently down, which is worse than no
  target — it is an alert about the wrong thing. The other three apps declared the registry all
  along, so this was an omission rather than a decision. Each of the two now has a test that scrapes
  the endpoint over HTTP and asserts it answers with metrics, rather than looking for a registry
  bean: the bean is not the promise.

- **`directory` was accepted and silently ignored by the forms and rule engines.** The workflow
  engine's `GitImportProperties.GitRepository` has a `directory` field, so
  `WORKFLOW_GITIMPORT_REPOSITORIES_0_DIRECTORY` scopes the scan to a subdirectory of the clone. The
  forms and rule copies of that class did not, so their equivalents were accepted by relaxed
  binding — which never complains about a property nobody owns — and changed nothing.

  Pointed at a repository that is not exclusively definitions, both engines walked the entire clone:
  a parse error per unrelated YAML file, and — the real risk — anything that happened to look like a
  definition imported as one.

  Both now carry the field and the `resolveScanRoot` / `pruneKey` handling their workflow
  counterpart already had, including the guard that refuses a directory escaping the repository
  root. That guard matters more than its size: the root it resolves against is the throwaway clone
  the import deletes afterwards, so a `directory: ../..` that normalised instead of being refused
  would walk, prune against, and then delete whatever it found outside.

  Three copies of one properties class is what produced this, and they are still three.

### Notes
- **Known issue: `/_worker/taskOverrides/new` hangs the browser.** Mateu renders `TaskOverride`'s
  three nullable numeric fields — `durationMs`, `failuresBeforeSuccess`, `replyTimes` — as
  `vaadin-integer-field`, and a null arrives as `NaN`: the field clears itself, the clear counts as
  a change, and it is set again, without end.

  Isolated both ways on Mateu 3.0-alpha.291: making those three fields primitive opens the form,
  restoring them hangs it again. Not worked around, because the nullability *is* the meaning —
  `durationMs` null means "inherit from `default`" and `0` means "finish instantly", and a primitive
  cannot express the first.

  Until it is fixed, create overrides through the API or in the `task_override` table. Everything
  else on both worker pages works. The guide says so, and a disabled browser test carries the
  reproduction and passes against a build with those fields made primitive.

## [2.2.1] - 2026-08-19

A patch release, and every entry is something that shipped broken in 2.2.0 or earlier. Two of them
were invisible until something was finally pointed at them: a feature that could not answer a
request, and an image whose vulnerabilities nothing had ever scanned.

### Fixed
- **The worker image shipped four CRITICAL CVEs, and 2.2.0 published it anyway.** The worker was
  the only one of the five standalone apps missing both halves of what keeps the others clean: it
  parented off `spring-boot-starter-parent` **4.0.4** while orchestrator, forms, rules and projector
  are on 4.0.7, and it declared none of the security overrides they each carry. So it went out with
  `tomcat-embed-core` 11.0.18 (three CRITICAL), `jackson` 2.21.1 and `micrometer-core` 1.16.4 —
  25 HIGH and 4 CRITICAL in total, every one of them transitive.

  Neither absence was deliberate. That pom predates the app being published as an image, and until
  2.2.0 added it to the release workflow nothing had ever scanned it: the image had been pushed by
  hand, unscanned, for months. Adding the scan is what found this, on its first run.

  Now aligned with the other four — parent 4.0.7 and the same overrides — and verified with Trivy
  against the built image, with the flags the workflow uses: 0 findings, in the Alpine base and in
  the jar. **`worker-standalone-app:2.2.0` and the `latest` it moved should be treated as
  vulnerable and replaced by this release.**

- **Git webhooks never worked in a released build.** Every `POST` to
  `/workflow/webhooks/{provider}`, `/forms/webhooks/{provider}` or `/rules/webhooks/{provider}`
  answered 500 with `Name for argument of type [java.lang.String] not specified`, before the
  signature was verified and whatever the payload said. The three controllers declare `provider`
  as a bare `@PathVariable String`, so Spring binds it by parameter name — and the reactor
  compiled without `-parameters`, so no `MethodParameters` attribute reached any jar it published.
  There is no Spring Boot parent here to switch that on, and configuring `maven-compiler-plugin`
  at all is what silenced javac's own default, so the omission was invisible: the feature was
  documented, unit-tested and shipped, and the only thing it could not do was answer a request.

  The unit tests could not have caught it. They call `controller.webhook(...)` as a plain object,
  which is the right shape for the routing and verification logic but never reaches the mapping
  layer, and the mapping layer is the whole of the bug. There is now a MockMvc test for the
  workflow engine's webhook that goes through the dispatcher, so the flag cannot be lost silently
  again.

  Fixed for the class rather than the three sites: `<parameters>true</parameters>` on the root
  pom's compiler plugin, which is what the Boot parent would have contributed.

### Changed
- **The release scans its images before publishing them, not after.** The five images were pushed
  as they were built and scanned afterwards, which makes the scan a report rather than a gate —
  2.2.0 published all five and *then* failed on the worker's CVEs, so the bad image was on Docker
  Hub under both its version tag and `latest`, and the projector's scan never ran at all because
  the failing step skipped it. Each image is now built into the runner's daemon, all five are
  scanned, and only then are they pushed — in a single step, because five push steps failing
  part-way through would leave exactly the half-published state this ordering exists to prevent.

  Maven Central still publishes before any image is built, so a failing scan still leaves a
  published version behind on the immutable side. That is a separate decision, not an oversight.

### Notes
- `forms-engine` rose from 44.0% line coverage to 75.7%, and `rule-engine` from 42.8% to 75.8%,
  with their floors raised to match. Nothing was chosen to move a number: the classes covered are
  the adapters at each engine's edge — the JPA repositories, the Kafka consumer, the MCP tools, the
  REST and gRPC read APIs, and the Git import — each the only implementation of a contract somebody
  else depends on, and each at or near zero. `TESTING.md` records the figures and what they mean.

## [2.2.0] - 2026-08-19

A release about what a definition can say, and how it reaches the engine. Every change here is
additive: a definition written for 2.1.x means the same thing to 2.2.0, with the one exception
called out under *Changed*.

### Added
- **The worker app is now a test instrument: it plays back whatever scenario you ask for.** Testing
  a workflow meant answering its tasks, and answering its tasks meant writing a worker — one per
  scenario, or one with a branch per scenario, until the scaffolding outnumbered the workflow under
  test. The worker app now does no work at all. A process states what its tasks should do in a
  `TEST_CONFIG` variable, and the worker plays it:

  ```json
  {
    "default": { "durationMs": 200, "outcome": "COMPLETED" },
    "tasks": {
      "reserve-seat": { "durationMs": 500, "variables": [{ "name": "seatId", "value": "12A" }] },
      "charge-card":  { "outcome": "ERROR", "reason": "card declined" },
      "notify":       { "outcome": "NO_REPLY" }
    }
  }
  ```

  The keys are step ids — the engine sends an empty task id for every `ACTION` step, filling that
  field only for `USER_TASK` and `RULE`. A task can state its duration, its outcome, the reason it
  failed, the log lines it emits and when, the variables it hands back, how many of the first
  attempts to fail before succeeding, how many times to send its reply, and whether to ignore a
  cancellation. Three of those exist for states no
  ordinary worker can be asked to produce on demand: `NO_REPLY` is a worker that took the task and
  hung, which is what the step timeout is written for; a duplicate reply and a reply after
  cancellation are workers misbehaving, and what the engine does with them is a property of the
  engine worth being able to point at.

  Unknown properties and malformed JSON fail the task with the parse error as its reason, on the
  process you started. A misspelled `durationMS` quietly meaning "two seconds" would turn a test
  that proves nothing into a test that looks like it passed.

  It also records every task it is given, and offers a UI at `/_worker` for browsing them and
  canning a different reply for next time — for the processes you cannot edit. `TEST_CONFIG` always
  wins over a stored override: a suite whose result depends on a table someone edited by hand last
  Tuesday is not a suite. Every recorded row says which of the two answered it, because that is the
  first question anyone asks when a run surprises them.

  New module `modules/test-worker`, deliberately outside the `io.mateu.workflow` package tree so
  that everything which scans the engine's packages does not sweep up a worker binding and two JPA
  stores from any classpath that happens to contain it. `modules/sample-worker` is untouched and
  stays what it was — the hundred-line worker people copy.

  `DIST-13` (`Dist13TestWorkerScenariosTest`) drives the whole thing against a real orchestrator
  over real PostgreSQL and Kafka: a saga completed, a saga rolled back, a flaky step retried, a
  silent step timed out, and two processes disagreeing about the same task at once. It earned its
  place twice on the first run — the worker had assumed a retry arrives as a new task execution
  (the engine re-dispatches the same one, so the count never left 1 and a flaky step failed
  forever), and had led with task ids in a protocol that sends them empty.

- **Definitions can be imported from a directory on disk, not only from Git.**
  `workflow.directory-import.directories` and `forms.directory-import.directories` (or
  `WORKFLOW_DEFINITIONS_DIRS` / `FORMS_DEFINITIONS_DIRS` in the standalone apps) name directories
  scanned at startup:

  ```yaml
  workflow:
    directory-import:
      directories:
        - /definitions/workflows
  ```

  Git import reads what is **committed**, which is what a deployment wants and exactly what the
  loop where someone is *writing* a definition does not: edit, commit, restart, discover the commit
  was the step you forgot. A mounted volume of definitions had no other way in — forms have no
  classpath loading at all, and the workflow one needs the files inside the jar.

  Pruning, provenance and the per-file error handling are the same as for a repository, because it
  is the same code: importing a directory is what the git import already did once the clone
  finished, and it now lives in `ImportWorkflowDefinitionsFromDirectoryUseCase` /
  `ImportFormsFromDirectoryUseCase`, which the git import calls. A directory that is not there is
  reported as an error rather than passed over — a typo in a mount path should not look like an
  empty definition list.

- **A form field can declare its choices, as value/label pairs.** A field that picks from a fixed
  list — `radio`, `select`, `combobox`, `listBox`, `choice` — had no way to say what the list is,
  so a definition either left the picker empty or spelled the choices out in the field's
  description and hoped:

  ```yaml
  - id: decision
    label: Decision
    dataType: string
    stereotype: radio
    options:
      - value: WALK
        label: Walk the guest to another hotel
      - value: REFUND
        label: Refund the reservation
      - value: REJECT          # no label → the user sees "REJECT"
  ```

  The value is what the form submits and what the process variable ends up holding; the label is
  what the user reads. Keeping them apart is the point: the workflow's guards stay written against
  stable codes (`decision == 'REFUND'`) while the wording changes freely. The visual form editor
  edits the pairs and previews the real choices, and `form-definitions.md` documents the field
  format — which until now described a `type: SELECT` / `options: ["A","B"]` shape the schema has
  never accepted.

- **…or fetch them from a REST endpoint, with `optionsSource`.** A list written into a definition
  says what the choices were when it was authored; when they are a catalogue or a directory, what
  you want is what they are now:

  ```yaml
  - id: country
    label: Country
    dataType: string
    stereotype: select
    optionsSource:
      url: https://restcountries.com/v3.1/all?fields=cca2,name
      valuePath: cca2
      labelPath: name.common
  ```

  The engine only carries the descriptor — it never calls the endpoint. The fetch is the renderer's,
  through mateu's `RestDataSource` / `@RestOptions`: a form talking to any REST API without the
  backend in the middle. `url`, `headers` and `body` interpolate `${state.x}`, so one field's
  choices can depend on another's answer and refetch when it changes. A field declares `options` or
  `optionsSource`, never both, and the schema rejects one that declares both.

  `proxy: true` moves the fetch from the browser to the server — no CORS, and a `${secret.X}`
  placeholder resolved server-side instead of shipped to the client. Mateu never takes a proxied
  endpoint from the request (it would be an open relay), so the task pages declare what they carry
  through mateu's `RestSourceSupplier` (3.0-alpha.291): what the server fetches is only ever what
  the stored definition declares. Without it, the fetch is the browser's and the endpoint must be
  reachable from there.

- **`onFalse` on a precondition link: `WAIT` (the default) or `DISCARD`.** What a false condition
  means used to be decided by where it was written — a guard on a link held the step and kept the
  process open around it, a step-level `preconditionExpression` discarded the step and let the
  process finish. Those are two different statements, and both are worth making about one route
  in, so the link says which:

  ```json
  "preconditions": [
    { "stepId": "validate", "expression": "ratePlan == 'NON_REFUNDABLE'", "onFalse": "DISCARD" }
  ]
  ```

  This is what an optional or exclusive branch wants and what a link could not say before: the
  step is skipped when the condition does not hold, without the condition also having to apply to
  every other route into the step. `WAIT` is the default, so every existing link keeps its
  behaviour, and the property is written back out only when it is `DISCARD`.

### Fixed
- **Annotation processing was on by accident, and pruning a dependency turned it off.** Since JDK 23
  javac no longer runs processors found on the classpath, and maven-compiler-plugin follows it, so
  whether a module got Lombok and Mateu's UI registrations was decided by whether some dependency
  happened to pull a processor in. `sample-worker` is where it surfaced — dropping the Mateu UI
  dependencies it never used cost its `@Slf4j` classes their `log` field, reported as a missing
  symbol rather than as "nothing was processed" — but every module was one dependency change away
  from the same silence. The parent pom now says `<proc>full</proc>`.
- **The worker image could never have been built from its Dockerfile.** Two independent reasons:
  the builder stage ran `mvn dependency:go-offline` against a pom depending on
  `io.mateu.workflow:*:1.0-SNAPSHOT`, which is published nowhere, so it failed on the first line it
  ran; and the `COPY` named `app-*.jar` while the artifact is `worker-standalone-app-*.jar`, left
  over from the template the file was copied from. Neither had ever run — the image on Docker Hub
  was pushed by hand from a laptop. It is now runtime-only, from a jar the reactor built, which is
  the same shape as the `demo/*/Dockerfile.runtime` files the images that do get built come from.
- **The worker's healthcheck probed an endpoint the app did not serve.** `HEALTHCHECK` called
  `/actuator/health` with no actuator on the classpath, on a hardcoded `8080` rather than
  `${SERVER_PORT}`, and the entrypoint activated a `prod` profile that has never existed.
- **The worker's context test tested a different application.** It declared an H2 datasource and
  `workflow.persistence=jpa` — a property that app does not read — while the app itself ran with no
  database at all, so the context it proved could start was not the application's. It now starts the
  real configuration, and asserts the binding, the stores and the pages are actually there.
- **`failuresBeforeSuccess` could never let a step through, and DIST-13 is how that was found.** The
  worker counted a step's attempts by counting its rows within the process, on the assumption that
  the engine retries by issuing a new task execution. It does not: it re-dispatches the *same*
  `taskExecutionId` and keeps the count itself. So the retry overwrote the very row being counted,
  every attempt looked like the first, and a step told to fail twice failed until the engine ran out
  of retries. It now counts deliveries of the task execution, which is what the engine's model
  actually offers.
- **`sample-worker` pulled 70 MB of native library into every image built from it.** It depended on
  `spring-cloud-stream-binder-kafka-streams`, which brings `rocksdbjni`, and on Mateu's UI — none of
  it imported by any class in the module, and nothing anywhere in the repository uses Kafka Streams.
  The worker app's jar went from 176 MB to 54 MB.

- **Forms saved as `.ecform` were never imported from git.** Both IDE plugins register `.ecform` as
  the form file type — it is what the visual editor writes and what the schema follows the user
  into — but the git scan looked only at `.json`, `.yaml` and `.yml`, so those forms were skipped
  in silence. Its workflow twin has always accepted `.ec`. Parsed as YAML, which reads JSON too.
- **The Maven plugin rejected every definition whose preconditions are declared as links.** Its
  structural checks read only `preconditionStepIds`/`preconditionStepId`, so a step declaring
  `preconditions` looked like it waited for nothing and the entry-point rule reported it as a step
  nothing would ever start — failing the build on a valid workflow. The same blindness quietly
  narrowed the dangling-reference, self-reference and cycle checks, which never saw those edges.
  It now resolves all three spellings in the engine's own order.
- **The conditions on `preconditions` links are JEXL-checked at build time**, as
  `preconditionExpression` and `correlationExpression` already were. They are the preferred place
  to write a condition, and an unparseable one there fails closed at runtime just as silently.

### Changed
- **A step-level `preconditionExpression` is folded into the step's incoming links.** A condition
  is about a route into a step; a step-level one is the special case where every route asks the
  same thing. `Step.resolvedPreconditions()` now ANDs it onto each link, so a guard has one home
  and the engine has one place that evaluates it — `shouldRunStep` no longer asks two questions.

  Behaviour is preserved, including the part that was never about *where* the condition was
  written: a false step-level expression **skips** the step (the branch was not taken, and the
  process may finish around it), while a false condition on a link **holds** it. That axis is now
  explicit as `GuardMode` on the folded link — `WAIT`, what a link condition has always done, or
  `DISCARD`, what a step-level one has always done — instead of being decided by the spelling.

  One consequence is a fix, and it can change which branch a flow takes: a `CHOICE` picks its
  successor by the condition **on the link**, and was blind to one written at step level. Such a
  successor looked unguarded — i.e. like the else branch — so a `CHOICE` could take the default,
  or lose a tie-break, in a case its author had guarded. It now reads that condition, picks the
  branch that matches, and no longer reports the successor as the default in the "CHOICE has no
  default branch" warning. Definitions whose `CHOICE` successors are guarded at step level should
  be re-checked: they now branch as written.

## [2.1.1] - 2026-08-18

### Fixed
- **The `projector-standalone-app` image shipped a vulnerable PostgreSQL driver.** 2.1.0's image
  bundled `org.postgresql:postgresql` 42.7.11 (CVE-2026-54291, HIGH — SCRAM-SHA-256-PLUS downgrade
  defeating man-in-the-middle protection) instead of the 42.7.12 every other artifact here uses.

  The app parents off `spring-boot-starter-parent` rather than the EventConductor root, so the root's
  security overrides never reached it and the Boot BOM's own version won. Every other app repeats
  those overrides for exactly this reason; the new one did not, and the release pipeline scans images
  *after* pushing them, so 2.1.0's projector image reached Docker Hub before the gate caught it.

  **If you pulled `projector-standalone-app:2.1.0` or `:latest` before this release, re-pull.** No
  other image and no Maven Central artifact is affected: the driver is bundled only in that
  application's fat jar, and the application itself is not published to Central.

## [2.1.0] - 2026-08-18

Finishes the read side of sharding. Sharding shipped in 2.0.0 with the write side proven on a
cluster and the query side openly unfinished: each shard ran its own in-process projector, so the
fleet had as many partial answers to "what is running" as it had shards, and none for the whole.

It also closes a **correctness** gap that a fleet-wide read model does not close, and cannot — see
the placement claim below. Everything here is opt-in and additive: a single-cluster deployment, and
a sharded one that does not turn any of it on, behave exactly as they did.

### Added
- **A standalone projector (`projector-standalone-app`) and `workflow.projection.mode=remote`.** In
  remote mode the outbox relay diverts `ProcessStatusChanged` to a shared `process-index` topic
  instead of the shard's own `outbox`, the in-process projector is not created, and the engine reads
  the index from a read database. `listInFlightProcesses`, `countProcessesByStatus`,
  `findByBusinessKey` and the command router's `processId → shardId` lookup answer for the fleet for
  the first time.

  The channel is shared rather than per-shard for the same reason `messages` is: **no shard count
  appears in it**, so adding or draining a shard changes nothing about projection. The projector
  does not depend on the engine — `ProcessStatusChanged` carries the whole projected shape precisely
  so a projector needs no entities, no write schema and no engine beans.

  Diverted, not duplicated. A second copy of the index in the shard's own database would be a
  partial index that looks like a complete one.

- **A synchronous placement claim (`workflow.sharding.placement.datasource.*`).** A business key must
  be placed on exactly one shard, and every redelivery of that creation must come back to it, or the
  per-shard creation guard cannot collapse the duplicate and the fleet runs two processes for one key
  — two sets of side effects, on two shards, that nobody is watching for. The ingress router used to
  answer that from the process-index, which is eventually consistent: a creation redelivered before
  the projection catches up finds nothing and is placed again, somewhere else.

  Placement is now claimed in one atomic statement whose winner and every loser read back the same
  answer. It **fails closed**: a creation that cannot be claimed fails rather than being routed
  anyway, because a failed creation is retryable at its source and a duplicated process is not
  repairable. A sharded deployment without a placement store still works and warns at startup, in
  the terms of the damage rather than of the setting.

  It does not reintroduce the bottleneck sharding removed: sharding exists because one database
  cannot absorb the per-*step* write stream, and a claim is one small insert per *process*.

- **A cutover backfill.** The projector image doubles as a Job (`--backfill.shards=0,1`) that seeds
  the read database from each shard's write tables — the index, so the fleet view is complete from
  the first query, and the placements, so the claim knows where existing business keys already live.
  Idempotent and safe on a live fleet. This is the only step in the design that needs the shard list.

- **`process-index`, a module of its own**, so the projector can depend on the read model without
  depending on the engine. Its JDBC store upserts atomically on PostgreSQL
  (`INSERT … ON CONFLICT … WHERE`): one round-trip instead of two, and the staleness guard stops
  depending on the caller being serialised per process.

- **Fleet checks in the benchmark** (`bench.fleet.jdbc.url`): the index is complete per shard (R8a),
  agrees with the shards on status (R8b — where an ordering bug shows up and nowhere else), and no
  business key is running on two shards (R8c). Added to the per-shard verdict rather than replacing
  it: a read model verified by reading the read model proves nothing, so the two sides are reached by
  different paths.

- **k8s manifests for the fleet half** — the shared database, the compacted `process-index` topic,
  the projector and the backfill Job, plus `deploy-shard.sh fleet` and `backfill`.

### Notes
- **The projection topic must be compacted.** Compaction is what makes the read database rebuildable:
  it keeps the last event per process forever at bounded size, so a projector replaying from the
  earliest offset reconstructs the whole index. Under the default time retention the same replay
  silently loses every process older than the window — a rebuild that appears to succeed. The shipped
  manifest sets `cleanup.policy=compact` before anything produces to the topic.
- **The index is derived and disposable; the placement table is not.** They share a database for
  operational convenience and have completely different durability requirements. Back it up for the
  placements. And do not prune placements casually: a row must outlive the window in which a
  duplicate creation can still arrive, or housekeeping reintroduces the very duplicate the table
  exists to prevent.
- **Not yet cluster-validated.** The write-side sharding in 2.0.0 was proven on a live two-shard run;
  this read side is proven by tests only. Getting sharding onto a cluster surfaced five deployment
  bugs, all configuration, and there is no reason to think this half is different.

## [2.0.0] - 2026-08-17

The first MAJOR since 1.0, for one reason: a field that did nothing now does what it always said it
did, and a definition that names a `topic` other than `downstream` will be dispatched somewhere
else than before. See **Migration** below — it is short, and it only concerns definitions that set
the field.

The **definition format is unchanged and stays at schema version 1**
(`urn:eventconductor:workflow-definition-schema:1`). Every document that validated against 1.3.0
still validates: `topic` went from required to optional, which only relaxes. The MAJOR is about
behaviour, not format, and nothing needs rewriting to be *accepted* — only steps that named a topic
need looking at to keep going where they were going.

### Added
- **`topic` routes a step to a worker pool of its own.** The field has been in the definition
  schema since the beginning, described as "the Kafka topic to dispatch the task to" — and nothing
  read it. `Step.topic()` had no callers anywhere in the engine, and `KafkaDownstreamEventPublisher`
  sent every task to a hard-coded `"downstream"`, so a step naming `order-validator` went exactly
  where a step naming nothing went. It now goes to `order-validator`.

  A topic with no binding of its own is a dynamic destination, created by Spring Cloud Stream on
  first use, so naming one costs the application no configuration. A step that names none keeps
  going to `downstream`, which is the default and the overwhelmingly common case.

  **The step's cancellation follows its task.** `TaskCancellationRequested` — sent when a process is
  cancelled, when a step is stepped over, and when a task times out — goes to the topic that task
  was dispatched to, not to the default. Sent to the default while the task ran on a pool of its
  own it would reach nobody, and the step would run to its `timeout` instead of stopping: a failure
  with no error in it, which is why `KafkaDownstreamEventPublisherTest` asserts the address rather
  than only the payload. The destination is read from the step frozen on the `StepExecution`, not
  from the current definition, so a task already at a worker is cancelled where it actually went
  even if the definition has been re-imported since.

  `DownstreamEventPublisher.publish` takes the destination as a parameter rather than defaulting it,
  so a new call site has to say where its event goes. Embedded mode ignores it: there is one
  in-process `EmbeddedTaskExecutor` and no transport to route over, so it takes every task whatever
  the step says — routing to several in-process pools would be a different feature from naming a
  destination, and `java-api` no longer claims the bean name is matched against the topic, which it
  never was.

  **No migration.** The field already survives the database: steps are stored as JSON
  (`workflow_definition_entity.steps_json`, `step_execution_entity.step_json`), and both already
  carried `topic`. The `step_entity` table, which has no `topic` column, turned out to have no
  writers at all — `StepEntityRepository` has no callers — so it played no part in this.

- **A worker in kafka mode can finally say *why* a task failed.** `1.0-beta.022` fixed "a failing
  step recorded that it failed, and nothing about why" — but only on one side. In embedded mode the
  engine catches the worker's exception on its behalf and fills the `log` field of
  `UpdateStepExecutionCommand`, so the reason lands on the process. In kafka mode the worker answers
  with a `TaskStatusChanged`, which carries a status and variables and **no message**: there was
  nowhere to put the reason. So every kafka-mode failure reached the process log as "Task status
  changed to ERROR" and the explanation existed only in the worker's own stdout, if it logged at
  all. Whoever opened a rolled-back saga saw that it rolled back and nothing about what went wrong.

  `WorkerReply.failed(streamBridge, task, variables, reason)` publishes the reason as a
  `TaskLogEmitted` alongside the failure, so a failure reads the same in both modes. The reason goes
  **first**, and that ordering is the point: both sends are on the existing retry-or-throw path, so a
  broker that will not take the log line throws before anything has been reported at all and the
  task is simply redelivered. Reporting a failure and then losing its explanation would leave the
  engine acting on something nobody can account for, which is the state this exists to end. A null
  or blank reason sends nothing extra and behaves exactly like the three-argument overload, which
  stays — this is purely additive.

  The event was already accepted from `upstream` and recorded by `TaskLogEmittedEventHandler`; what
  was missing was any way to reach it from the API workers actually use. `WorkerReply.send(…,
  TaskLogEmitted)` is now public too, for a worker that wants to log progress rather than a failure.

### Changed
- **`topic` is no longer required on an `ACTION`.** It was required by the schema while nothing read
  it, which made it a field every author had to write on every ACTION step for no effect. The
  requirement did not even hold where it mattered: `WorkflowDefinitionValidator` validates the
  **serialised** definition, and Jackson writes `"topic": null`, which satisfies a JSON Schema
  `required`. A definition omitting it imported cleanly and only the IDE plugins complained — the
  rule nagged the author and protected nothing. It is now optional with a documented default of
  `downstream`, in the engine schema and in the copies the VSCode and IntelliJ plugins bundle.

- **The worker guide no longer teaches the bug.** Its example caught `Exception e` and called the
  three-argument `failed(...)`, discarding `e` without so much as logging it locally — the exact
  shape that makes a failed step unexplainable, copied from the documentation into real workers. It
  now logs and passes the reason.

### Migration
- **A step that names a `topic` other than `downstream` now goes there.** Until this release its
  value was ignored and its task arrived on `downstream` regardless, so a definition carrying a
  decorative topic — written against the documentation, or copied from the example in the AI
  reference, which gave two steps two different topics — has been working only because the field
  did nothing. Such a step will now be dispatched to a destination nobody consumes, and a task sent
  where no worker listens fails silently: nothing refuses it, and the step sits until its `timeout`.
  Before upgrading, either point each `topic` at a destination a worker really consumes, or remove
  it so the step goes to `downstream` as it has been doing. Steps with no `topic` are unaffected.

## [1.3.0] - 2026-08-14

### Added
- **`onTimeoutStepId` — route a step's timeout forward instead of failing.** By default a step that
  times out (after any retries) is a failure: it ends `TIMEOUT` and the process errors. A step may
  now name an `onTimeoutStepId` — its own on-timeout branch — and the flow routes there instead; the
  timed-out step ends `TIMEOUT` but is **not** counted as a process failure. It is the forward-routing
  dual of compensation: compensation rolls *backward* over steps that already **succeeded**, while
  on-timeout routes *forward* because a step that timed out never succeeded (there is nothing of its
  own to compensate). This is the native way to say "if nobody actions this human task in 30s, cancel
  the booking" — previously only expressible by racing the step against a parallel `TIMER`/`FORK`. In
  the graph editor an on-timeout line is drawn with **shift+alt+drag** (from a task step), rendered
  amber with a ⏱ clock chip showing the timeout, and the token-flow animation follows it. See
  [On-timeout routing](https://eventconductor.io/guides/retries-timeouts-compensation/#on-timeout-routing).

### Changed
- **A `USER_TASK` (and `RULE`) can now declare a compensation.** The editor's compensation gesture was
  restricted to `ACTION`/`PROCESS`/`WAIT_FOR_MESSAGE`/`DYNAMIC`; it now covers every **task step** —
  `ACTION`, `USER_TASK`, `RULE`, `WAIT_FOR_MESSAGE`, `PROCESS`, `DYNAMIC` — since a completed human task
  or rule has an effect worth undoing. The same set is what may carry an `onTimeoutStepId`.

## [1.2.0] - 2026-08-13

### Added
- **`CHOICE` — an exclusive-split gateway.** Where a `FORK` takes every eligible branch, a `CHOICE`
  takes exactly one: the first successor whose per-link guard holds, evaluating them from the longest
  guard expression to the shortest (most specific first), with an unguarded successor as the default
  (`else`), tried last. The pick **latches** — once a branch has started, a later change to the
  variables a guard reads cannot hand the split to another — and a `CHOICE` whose guards are all false
  with no default takes no branch and lets the process complete (a build-time warning flags the
  missing default). It is the split counterpart of the `XOR` join, which is how its branches should
  reconverge, and renders as the amber "×" gateway. See the
  [step types reference](https://eventconductor.io/reference/step-types/#choice).

### Changed
- **The graph editor is now a proper diagramming surface.** A left palette carries one item per step
  type, each drawn as the node it drops. Drag a palette item onto the canvas to create a node, or onto
  an existing node to create it connected as a successor. A step's **type is fixed at creation** (edit
  the YAML to change it). Preconditions and compensation are wired on the graph rather than in a form:
  **shift+drag** draws a precondition line, **alt+drag** draws a compensation line (only from a
  compensable step — `ACTION`/`PROCESS`/`WAIT_FOR_MESSAGE`/`DYNAMIC`), and selecting a connection edits
  that link's precondition — and a `?` **Help** button in the toolbar lists these gestures so they are
  discoverable. Connections are drawn as arrows. The token-flow animation opens paused; a retrying step
  pulses red once per failed attempt before it succeeds, and a slow step (a human task, a wait, an
  AND-join) lingers with a single ping instead of repeating. The same editor ships in the VSCode and
  IntelliJ plugins.

## [1.1.0] - 2026-08-10

### Added
- **Dynamic workflows: a step that grows the running process.** A new `DYNAMIC` step type is
  dispatched to a worker like an `ACTION`, but its reply may return a batch of new steps to add to
  the process it is running in — so a flow can decide its own shape at runtime (a fan-out whose
  width is only known once the work starts, a plan a worker computes and then executes). The worker
  sends them with [`WorkerReply.inject(...)`](https://eventconductor.io/reference/java-api/) (or
  `injectAndComplete(...)`); the message is `StepsInjected`. Injection is **add-only** — it never
  rewrites or removes existing steps — and the worker supplies each step *with its own
  preconditions*, because there is no default wiring: an injected step with no precondition is
  simply unreachable, a visible bug in the graph rather than something the engine papers over. The
  batch is validated engine-side as a whole (unique ids that do not collide with the process's
  steps, every precondition reference resolved, no cycle introduced) and, if anything fails, the
  **whole batch is rejected and the `DYNAMIC` step is failed** with the reason — so a bad injection
  is a failed step, not a silently dropped one. Only a `DYNAMIC` step may inject. Recursion is
  allowed (an injected step may itself be `DYNAMIC`) but bounded by two step-budget guards: the
  engine-wide `workflow.dynamic.max-steps-per-process` (default `500`) and a per-definition
  `maxSteps` override. Injected steps are marked in the process diagram — a dashed accent border and
  a ⚡ corner badge — and carry their provenance (`injectedByStepExecutionId`, the `DYNAMIC` step
  execution that added them), which also makes a re-delivered injection exactly idempotent. See the
  [Dynamic Workflows guide](https://eventconductor.io/guides/dynamic-workflows/).

## [1.0.1] - 2026-08-10

### Added
- **Failed steps are badged in the process diagram.** A completed step carries a green check in its
  bottom-right corner; a failed (`ERROR`) step used to be marked only by its red border. It now gets
  a matching badge — a white cross in a red circle — so a failure reads as clearly as a success at a
  glance. Cancelled steps stay unbadged, and a compensation keeps its undo arrow.

## [1.0.0] - 2026-08-09

First stable release. The formats, configuration and metrics documented here are the frozen 1.0
public API.

### Changed
- **The step property `rollbackable` is now `compensable`.** The engine calls it compensation, so
  the field that turns it on now matches. Definitions and in-flight state written with `rollbackable`
  keep working unchanged — the field is read through a `@JsonAlias`, so old JSON still deserialises,
  and a migration renames the definition table's column — but new definitions should use
  `compensable`, and the JSON schema, examples and docs now use it throughout.

### Fixed
- **Compensation no longer runs for the step that failed.** A saga rolls back by undoing the work
  that *committed*, in reverse — so it compensates the steps that completed successfully before the
  failure, and not the one that failed, which by definition committed nothing to undo. The engine
  used to compensate the failed step as well (treating "it attempted its work" as enough), which
  could reverse work that never happened. Now only `COMPLETED` steps are compensated; a step that
  ends in `ERROR` or `TIMEOUT` triggers the rollback but is not part of it and keeps its terminal
  status as the record of why the process rolled back.

- **A step's timeout no longer counts the time it spent queued.** The clock started when the
  orchestrator marked the step started and wrote its dispatch to the outbox, so everything before a
  worker saw it — outbox residence, the relay, the broker — was charged against the step's own
  execution budget. Under load that turns a backlog into failures rather than latency: once the
  dispatch backlog outgrows the timeout, steps expire before anyone could have run them, their
  retries expire with them, and their sagas roll back. A deliberate 120/s saturation run produced
  12,517 `ERROR` and 3,035 `COMPENSATION_FAILED` that way — business state left half-undone, none of
  it a worker doing anything wrong, while the outbox itself had lost nothing and drained cleanly
  afterwards at ~240/s.

  The clock now starts when the dispatch has actually been relayed out. Two published contracts
  already described it this way and neither was true: `timeout` is "Maximum execution time" in the
  definition schema, and `eventconductor.step.duration` is "from dispatch to final status" in the
  observability reference. Both derive from the same field, so one fix makes both so — and step
  duration now measures execution rather than execution plus queueing.

  A queue is capacity, not failure: a step waiting for a worker now simply waits, and shows up in
  `eventconductor.steps.stalled` if it waits too long, which is the signal built for it.

### Added
- **Tests for the paths whose failure mode is silence.** The outbox drain (`OutboxDrain`), where
  delivering before marking Sent is what makes the at-least-once guarantee, and a refused delivery
  must leave its row Pending — the shape of the defect that lost 71 of 642,912 messages during a
  broker outage. The boot-time rearm (`InFlightStepRearmRunner`), where a missed step is not
  un-timed-out but invisible: never scanned again, its process stopped for ever with nothing logged.
  And the tracing bridge, whose entire contract is that tracing failures never reach the work.
- **The 1.0 public surfaces are pinned as literals.** Meter names and tags for all four metric
  adapters, and the MCP tool names for the workflow, forms and rules engines. Both are listed as
  stable in `versioning.md` and both have consumers outside this repository — a Grafana dashboard,
  an alert rule, someone's assistant configuration — so a rename broke them and broke nothing here.
  Asserting the constants would not have caught it; the tests assert the published strings.
- **The filesystem half of Git import**, including the guard that stops a configured
  `directory: ../..` from walking out of the throwaway clone, and the rule that one unparseable
  definition costs that file rather than aborting the import of every file after it.

### Changed
- **The coverage gate now measures the code that carries the risk.** It asked for 85% of lines and
  passed, over a bundle that excluded the outbox, the schedulers, the JPA repositories, the message
  REST API, the MCP tools, the autoconfiguration and the Git import. Two exclusions remain —
  generated gRPC stubs and the Vaadin view classes — and the gate is now a per-module floor set just
  under what each module measures, so no module can regress. Over the honest scope the repository is
  at 65.7% per module and 76.4% aggregated; `TESTING.md` records both and how to reproduce them.
- `InFlightStepRearmRunner.rearmOnce` and two Git-import helpers widened from private to
  package-private so a single pass can be driven without the retry thread or a repository to clone.

### Fixed
- **The engine's own migrations never ran in any of the three standalone applications.** The
  initializer that applies them was guarded by `@ConditionalOnSingleCandidate(DataSource.class)`,
  which asks whether the data source's *bean definition* is visible at the moment the condition
  runs — and in a real boot of these apps it is not. The condition reported "did not find any beans"
  while Hikari's own autoconfiguration matched in the same report, so the bean was never registered
  and not one migration was applied. Nothing failed, because `ddl-auto` defaults to `update` and
  Hibernate built the schema instead — without a single index, which is the exact slow failure
  1.0-beta.025 exists to prevent. Under the chart's `DDL_AUTO=validate` the apps did not start at
  all. The data source is now resolved when the bean is *created* rather than when it is *defined*,
  which takes autoconfiguration ordering out of the picture; an ambiguous set of data sources now
  says so instead of silently skipping. The autoconfiguration's own test could never have caught
  this — an `ApplicationContextRunner` orders the autoconfigurations by construction — so each app
  now has a `@SpringBootTest` that boots it the way it really boots.
- **`forms-standalone-app` kept every form definition and task execution on the heap.** It set
  `workflow.persistence`, which the forms engine does not read, and never set `forms.persistence` —
  so an application wired to PostgreSQL, shipping forms migrations and running under
  `DDL_AUTO=validate` lost all of it on restart. It also meant the task list was permanently empty:
  `Tasks`, `TasksV2`, `TasksWidget` and `CancelTaskUseCase` read the JPA repository directly, so
  they queried a table nothing was writing to. Now `forms.persistence: ${FORMS_PERSISTENCE:jpa}`,
  as `rules.persistence` already was.
- **A form silently lost a field to any other form that reused its id.** `field_entity` was keyed on
  the field id alone, but a field id is unique only *within* its form — `form-schema.json` says so,
  and git-imported definitions use human slugs (`approved`, `comment`) that repeat freely. Saving
  the second form re-parented the row and the first form's field was gone. The key is now
  `(form_id, id)`. Three more that had never run in production alongside it: a field dropped from a
  definition survived the save that dropped it, deleting a form orphaned its fields (which
  git-import's prune path hits), and field order was whatever the database returned — now stored,
  because a form renders its fields in order. A field that omits the optional `stereotype` no longer
  throws on save; it defaults to `regular`, as the schema documents.

## [1.0-beta.025] - 2026-08-06

The schema travels with the engine.

A workflow engine you can embed has to bring its own tables, and this one did not: the migrations
shipped with the standalone applications, so embedding it meant running on whatever `ddl-auto`
built — which has no indexes at all. It was invisible, because nothing fails; it just gets slow.
The engine now carries its schema in its own jar and applies it itself, into a history table of its
own, and says so out loud when it cannot.

### Fixed
- **The engine now ships and applies its own schema.** The Flyway migrations lived in
  `apps/*-standalone-app`, not in the engine modules, so they existed only for the deployment shape
  we happen to ship. Anyone **embedding** the engine got no migrations at all: `ddl-auto=update`
  built tables and primary keys and no indexes — Hibernate's update path emits no index DDL — so
  every deadline scan, outbox claim and message correlation ran as a sequential scan, silently. The
  documented advice for embedders (`spring.flyway.enabled=true`) could not have worked either: the
  SQL was not on their classpath. The migrations now travel in `workflow-engine`, `forms-engine` and
  `rule-engine`, and each engine runs its own at startup, embedded exactly as in the standalone apps.
- **The engine's migration history is kept away from the host application's.** A host's migrations
  are numbered from V1 and so are the engine's; one shared `flyway_schema_history` collides the two
  numbering spaces and the second to run fails validation on a checksum mismatch. Each engine
  records its history in a table of its own (`eventconductor_schema_history`, `…_forms`, `…_rules`)
  and never touches `flyway_schema_history`. `spring.flyway.*` keeps meaning what it meant: the
  application's own migrations.

### Added
- `workflow.schema.enabled` / `workflow.schema.table` (and the `forms.schema.*` / `rules.schema.*`
  equivalents) — whether an engine applies its own migrations, and where it records them.
- **A startup warning when the engine runs on a schema it is not managing.** Reached by running
  `workflow.persistence=jpa` without `flyway-core` on the classpath, or with
  `workflow.schema.enabled=false`. Both are legitimate; running indexless without knowing it is not.
- Tests for the case that was never covered: an application with a data source and no
  `spring.flyway.*` configuration of its own. They immediately caught an ordering defect — the
  schema autoconfiguration evaluated its condition before the data source existed, so an embedder
  would still have got nothing.

### Changed
- The standalone apps no longer carry the migrations or configure Boot's Flyway for them. They keep
  their historical history-table names through `FLYWAY_TABLE`, so **an existing deployment upgrades
  in place with no manual step**. The Helm chart sets `WORKFLOW_SCHEMA_TABLE` / `FORMS_SCHEMA_TABLE`
  / `RULES_SCHEMA_TABLE` in place of `SPRING_FLYWAY_TABLE`; its `*.flywayTable` values are unchanged.
- `flyway-core` is an optional dependency of the engine modules: a run with
  `workflow.persistence=memory` needs no database and should not carry a migration tool. Embedders
  using `jpa` add it (plus the driver module, e.g. `flyway-database-postgresql`).

## [1.0-beta.024] - 2026-08-06

The gate earns its keep.

The Trivy image gate that landed in beta.023 immediately did the job it was added for: it caught
fixable HIGH/CRITICAL CVEs in core dependencies that would otherwise have shipped silently — Spring
Boot and Spring Framework (security bypass, DoS, XSS), Tomcat (HTTP/2, authentication bypass),
Jackson 2.x and 3.x (arbitrary code execution), Spring Data, Spring for Kafka, the PostgreSQL JDBC
driver, and Alpine OS packages. This release remediates all of them to a clean image.

### Security
- **Spring Boot 4.0.4 → 4.0.7**, which bundles the coordinated Spring fixes (Framework 7.0.8,
  Data Commons 4.0.6, Spring for Kafka 4.0.6, Jackson 3.1.4, Tomcat 11.0.22). Applied to the engine
  library modules (via the reactor root) and to the orchestrator/forms/rules apps (which parent off
  `spring-boot-starter-parent`, so each app pom carries the bump).
- Explicit pins for what the Boot BOM does not cover: **Jackson 2.x → 2.21.4** (arrives via
  `json-schema-validator`; Boot 4 manages only Jackson 3.x) and **PostgreSQL JDBC → 42.7.12**.
- **`apk upgrade`** on the container base images (Alpine → 3.23.5) for the OS package fixes.
- The orchestrator image now scans clean under the release Trivy gate (alpine 0, app.jar 0).

## [1.0-beta.023] - 2026-08-05

The last blockers before the promise.

The hardening a workflow engine cannot go to 1.0 without: a rule can no longer reach out of its
sandbox, a fast-failing step can no longer hammer the thing it depended on, and a rollback that
cannot finish can no longer do so in silence. This beta also writes down the 1.0 compatibility
promise before making it — see [Versioning & Compatibility](doc/src/content/docs/reference/versioning.md)
for exactly what will, and will not, be covered from 1.0.0.

### Security
- **Rule expressions now run sandboxed.** The `rule-runtime` JEXL evaluator built its engine
  without `JexlPermissions.RESTRICTED`, unlike the workflow-engine's precondition evaluator. Rule
  `when`/`then` expressions come from untrusted sources (imported from Git, edited in the UI), so an
  attacker who controlled a rule could reach `Runtime.exec`, `System.exit` or reflection — arbitrary
  code execution on the rules service. The evaluator is now restricted to match the engine's.
- **Docker image release now fails on HIGH/CRITICAL CVEs.** The three Trivy image scans in the
  release workflow ran with `exit-code: '0'`, so vulnerabilities were reported but never blocked a
  publish. They now gate the release (`exit-code: '1'`, `ignore-unfixed` retained).
- **`rule-engine` upgraded jgit 6.10.1 → 7.7.0**, matching `workflow-engine`/`forms-engine`.
  rule-engine also clones remote repositories, so it carried the same fetch/parse CVEs the other
  modules had already been bumped away from.
- **Standalone apps fail closed on the DB password.** The orchestrator/forms/rules configs defaulted
  `password` to `${DB_PASSWORD:user_password}`, so a bare-jar boot with the env var unset came up on
  a known password (contradicting the Dockerfiles, which state there is no default). The default is
  removed; Helm and docker-compose supply `DB_PASSWORD` as before.

### Changed
- **In-memory persistence warns loudly at startup.** `workflow.persistence=memory` (the default)
  keeps all state in the JVM heap and loses every running process on restart. The engine now logs a
  prominent warning so a non-durable store is a deliberate choice, not a silent one.
- **The bundled Grafana engine dashboard charts the engine's own metrics.** It previously showed
  only infrastructure (Kafka lag, executors, Hikari, HTTP). Added process running / outbox pending /
  stalled steps / compensations-failed stat panels (the alert-worthy gauges) and process-outcome and
  step-retry/compensation/dead-letter rate timeseries.

### Fixed
- **Auto-retry now backs off instead of hot-looping.** A failed step with retries left was
  re-dispatched immediately, so a worker that failed fast burned the entire retry budget in
  milliseconds and hammered the failing dependency. Failed steps are now parked in a new
  `AWAITING_RETRY` status for an exponential, jittered backoff (`workflow.retry.backoff-*`) and the
  scheduler re-dispatches them when the delay elapses. Manual retries still reset immediately.
- **A failed compensation is no longer silent.** When a compensation step itself failed after its
  retries, the saga rollback halted and the process was left in `ERROR`, half-rolled-back, with no
  terminal state, metric or alert — indistinguishable from a plain failure. Such a process now
  reaches the distinct, sticky terminal `COMPENSATION_FAILED`, increments the new
  `eventconductor.compensations.failed` counter and logs loudly.

### Added
- `eventconductor.compensations.failed` metric and the `COMPENSATION_FAILED` process status.
- `workflow.retry.backoff-base-ms` / `-multiplier` / `-max-ms` / `-jitter` configuration and the
  `AWAITING_RETRY` step-execution status.
- **A documented versioning & compatibility policy** (`reference/versioning`): what 1.0 keeps stable
  (definition formats, configuration, worker/Kafka contract, embedded entry points, HTTP/MCP surface,
  metric names) and what it explicitly does not (the internal Java model classes — program against
  the definition format, not the `WorkflowDefinition`/`Step` types).
- **Versioned definition-format schemas.** The workflow/rule/form JSON Schemas now carry a versioned
  `$id` (`…-schema:1`), so a future backward-incompatible format change is a distinct version rather
  than a silent break.

### Plugins — IntelliJ 0.1.3, VS Code 0.1.2
- **The editors ship the current graph.** Neither plugin's sources have changed since the last
  plugin release; what has changed is the component they carry, and they only carry a new one when
  they are released. Installed alongside `1.0-beta.022`, the editor was laying a definition out
  differently from the web viewer — it had the bundle from 4 August, before the rollback edges
  reached the layout. These builds bring compensation steps drawn amber once they have run, the
  rollback edges laid out (so a compensation sits to the right of the step it undoes rather than at
  the far left with its line drawn back across the graph), and a paused animation that stays paused
  when a node is selected.

## [1.0-beta.022] - 2026-08-05

A failure that says why.

An exception escaping an embedded worker has failed its step since the last release, and the
process recorded that it had failed and nothing about why — the reason existed only in the
application's stdout. Two separate things were dropping it, and the second one had been hiding
the first for as long as there has been an Errors tab: it was empty however badly a process had
gone, because it looked for a string nothing writes.

### Fixed
- **A failing step recorded that it failed, and nothing about why.** `UpdateStepExecutionCommand`
  has always carried a log line — a worker's message, or the exception the engine catches on its
  behalf in embedded mode — and the use case dropped it: the process log said "Task status changed
  to ERROR" and the reason existed only in the application's stdout. It is written to the process
  now, typed by outcome, so a failure lands where failures are read.
- **And where they are read was reading the wrong thing.** Log messages are stored as
  `MessageType.name()` — "Error" — and all four readers compared against the lowercase literal, so
  the Errors tab of a process was empty however badly it had gone, its errors appeared in the
  Messages tab instead, and the graph's hover card never had a reason to show. Matched
  case-insensitively now, which covers the rows already written.
- **Selecting a node started the animation the operator had paused.** Focusing belongs to the
  simulation — it picks the paths the token will take and lights them while the rest of the graph
  falls back — so on a paused graph a click now selects the node and leaves the picture neutral,
  clearing any focus left over from before the pause. The token itself was already staying
  stopped; it was the lighting that read as it starting again.

## [1.0-beta.021] - 2026-08-05

The mode we were the only ones running.

Kafka mode worked in the standalone application, in the benchmark and in the distributed tests —
everywhere we run the engine ourselves — and could not work anywhere else, because the one
property that makes its consumers function was in each of those configurations and in none of the
documentation. An application that followed the README to the letter got a `ClassCastException` on
the first event of its first process, and its whole outbox dead-lettered behind it. The engine
brings its own bindings now.

The rest is a compensated saga finally looking like what it is: a process that finished.

### Fixed
- **Kafka mode did not work outside our own applications.** The engine's consumers take a batch —
  `Consumer<Message<List<DomainEvent>>>` — because a poll batch is committed as one transaction
  per process. A binding without `consumer.batch-mode` delivers one record and does not convert
  it, so the payload arrives as a `byte[]` and the first event dies with `ClassCastException:
  class [B cannot be cast to class java.util.List`; retries exhaust and every outbox event is
  dead-lettered. That property was set in the standalone application's YAML, in the benchmark and
  in the distributed tests, and appeared in no documentation at all — every snippet in the README,
  the configuration reference, the AI references and the scaffold skill wired the destinations and
  left it out. Those same snippets gave both consumers one shared group, which is the
  range-assignor trap fixed for our own configuration in `1.0-beta.015` and never fixed in the
  docs. The engine contributes its own bindings now — destinations, a group per binding,
  batch-mode — as the lowest-precedence property source, so anything an application declares still
  wins. It does not contribute `spring.cloud.function.definition`: that lists the functions the
  application composes, and a default would silently drop a worker's or the forms engine's. Also
  `spring.cloud.stream.function.definition`, in the README and the scaffold skill: that property
  has not been read since Boot 2.x.
- **A rolled-back process looked like one that had stopped halfway.** Reaching `COMPENSATED` only
  set the status: the steps the flow never reached stayed `CREATED` — indefinitely, on a process
  that is over — and the completion bar stayed frozen wherever the failure happened. A finished
  saga went on showing steps that looked like they were waiting their turn, at 43%. The steps that
  can no longer run are cancelled now, the same ones an END transition cancels, and the process is
  100% complete: the rollback ran to the end. The step that failed keeps its `ERROR`.
- **`COMPENSATED` is drawn green**, like `COMPLETED`. It was amber, which said "something here
  needs looking at" about a process that had already cleaned up after itself, and sat it next to
  the `ERROR` processes that do.
- **The rollback edges were drawn but never laid out.** ELK was given the flow and nothing else,
  so a compensation step — which declares no preconditions — was a node with no edges at all: it
  went to the first layer, at the far left, and its rollback line was then drawn from the middle
  of the flow back across everything in front of it, through whatever nodes were in the way. The
  layout gets those edges now, which puts each compensation in the layer after the step it undoes
  — to its right, where the eye looks for it, stacked above or below the flow rather than beyond
  it — and routes around what is already there. Definitions written either way lay out the same.

### Added
- **The demo images are published from CI**, by a `workflow_dispatch` job that builds the demo
  reactor once and pushes all seven, each labelled with the revision it was built at. They used to
  be built by hand with buildx: the ones on Docker Hub had been pushed three hours before the
  Dockerfiles they came from were committed, and nothing recorded which commit any of them
  contained. Their tag is `demo-0.1.0` now — the demo does not ship with the engine, and a tag
  shaped like an engine version reads as stale the moment the engine moves.

### Fixed (build)
- **The demo did not build from a clean checkout.** Five of its services depend on
  `io.mateu.workflow:shared:1.0-SNAPSHOT`, which nothing publishes; on any machine that had built
  the repository it was in `~/.m2`, so it appeared to build on its own.

## [1.0-beta.020] - 2026-08-05

One worker is not the engine — and a step with nothing to wait for is not a step that may run.

Both came out of the same afternoon with a proof-of-concept saga. A hotel service that accepted
the connection and never answered stopped every process in the JVM, not just its own, and the
symptom named nothing: the processes created afterwards sat with every step in `CREATED`, which
the UI describes as "waiting for its preconditions". And the compensation steps of that saga ran
in the happy path, because an anchor written without its guard is an ordinary edge — an anchor
they only needed because "no preconditions" meant "start immediately".

### Fixed
- **An embedded worker that blocked stopped the engine, and one that threw stopped its process.**
  Embedded dispatch calls the worker and waits for it to return, on the calling thread — which
  under `jpa` persistence is `embedded-outbox-relay`, the single thread draining the outbox and so
  the only one advancing every process in the JVM. One HTTP call to a service that accepted the
  connection and never answered froze all of them: no step-over ran, and processes created
  afterwards sat with every step in `CREATED`, which the UI describes as "waiting for its
  preconditions" and which looks nothing like a stuck worker.

  And an exception escaping a worker left its `StepExecution` exactly as it was, `PENDING`,
  waiting for a reply that was never coming; only the outbox row was parked as `Error`. Without a
  `timeout` on the step nothing would ever look at it again. The engine now records the throw as
  the step's failure, so retries and compensation engage. Reporting `ERROR` yourself is still the
  contract — a throw carries no variables and no message of your choosing.

### Changed
- **A step with nothing to wait for no longer runs.** Eligibility asked whether every
  precondition was satisfied, and every precondition of none is satisfied — so "no preconditions"
  meant "start immediately". That is why a compensation step had to be anchored to some step it
  had no relationship with and guarded with `"preconditionExpression": "false"`: a fiction whose
  only job was to keep the dataflow away from it, that had to be written correctly every single
  time, and that turned into a live branch of the happy path when it was not. A compensation is
  declared on the step it undoes and started by the rollback pipeline; it needs no way in of its
  own, and now it may have none.

  Only a flow's entry points run with no preconditions: `START`, and a `WAIT_FOR_MESSAGE` that
  begins a flow rather than sitting inside one. The roots rule becomes a reachability rule —
  a step with no preconditions that is neither of those nor another step's `compensationStepId`
  is rejected at load, because nothing would ever start it. Definitions using the false-guarded
  anchor keep working unchanged, in the engine and in the Maven plugin's build-time validation;
  the anchor was never real flow and is still ignored by the topology warnings.

### Added
- **A step that ran as a compensation is drawn amber in the process diagram**, with an undo badge
  instead of the green tick and a `COMPENSATION` chip on its hover card. A compensation that
  succeeds is `COMPLETED` like any other step, so it was drawn in the same green as the work it
  had just undone: a fully rolled-back saga read as a successful one with a few extra boxes. The
  graph already knew which steps those were — it draws their rollback edges — so nothing new is
  sent to it.
- **`workflow.embedded.worker-threads`** (plus `worker-queue-capacity` and
  `worker-shutdown-grace-ms`): hands embedded tasks to a bounded pool instead of running them on
  the dispatching thread. Off by default, because turning it on changes what delivery means —
  `Sent` becomes handed-off rather than finished, as it already is in `kafka` mode, so a task lost
  to a crash is recovered by the step's `timeout` rather than by redelivery, and two tasks of one
  process can be in flight at once. A full pool rejects, and the rejection is classified retryable
  so the outbox holds the message and offers it again rather than dead-lettering a queue for being
  busy.

## [1.0-beta.019] - 2026-08-05

The first time the whole thing was deployed to a real cluster — the engine and the seven demo
services, on Kubernetes, against one database — and it did not come up. Four separate reasons, none
of which a test or a lint could have found, because each of them only exists once the three
applications are pointed at one database and at one another. Two of them had been shipping in
releases for weeks: the rule engine's gRPC server has not started since `1.0-beta.009`, and the
chart named an image tag that was never published.

Nothing here changes how the engine behaves. It is the difference between software that passes its
tests and software that starts.

### Fixed
- **The orchestrator and the rule engine could not start next to the forms engine.** They share a
  database, each ships its own migrations numbered from V1, and all three wrote to Flyway's default
  history table: whichever started first put its V1 there and the other two refused to start on a
  checksum mismatch. Forms and rules now keep their own history tables, and all three baseline at
  version 0 rather than 1 — `baseline-on-migrate` reads a non-empty schema as "my tables are
  already here", which in a shared database means somebody else got there first, so the app skipped
  the baseline that creates its own tables and then failed on the first migration that touched one.
- **The rule engine's gRPC server never started**, in every release since `1.0-beta.009`: the stubs
  were generated with protoc 4.35.1 while grpc-java and Spring Boot's dependency management resolve
  protobuf-java 4.32.0, and generated code refuses to load on a runtime older than itself. The
  failing bean took the whole application context down with it. protoc is now pinned to the runtime
  the hosts actually get.
- **The database ran out of connections.** PostgreSQL allows 100 by default and the chart's own
  defaults ask for 96 — three apps, two replicas each, sixteen connections apiece — so anything
  else sharing it, including the demo's own services, was refused with "sorry, too many clients
  already". The chart now sets `postgres.maxConnections` (200), and the demo services take small
  pools out of it.
- **The chart deployed images that do not exist**: `appVersion` was the placeholder `0.0.0`, so
  installing straight from the repository left every pod in `ImagePullBackOff`. It names a real
  release, and the comment claiming CI pinned it is gone — nothing did.

### Added
- **A chart for the demo** (`charts/eventconductor-demo/`): the seven services, deployed as
  ordinary applications against an existing EventConductor release. Runtime images for the five
  that lacked them, and the gateway's routes, which point at localhost in the image and so answer
  "connection refused" to everything until a deployment tells them the real addresses.

### Documentation
- The Helm section of the deployment guide describes the chart as it is: the rule engine it also
  deploys, the password it requires to install at all, the values that matter, and the demo chart.


## [1.0-beta.018] - 2026-08-04

### Added
- **A process is one trace, not one per hop.** OpenTelemetry over OTLP was already wired and the
  documentation said the context propagated across the engine's asynchronous boundaries. It did
  not, for the boundary that matters: that boundary is a database row, not a network call. An event
  is written to the outbox inside the transaction that produced it and published by a relay thread
  afterwards, so auto-instrumentation saw a write in one trace and, later, a Kafka send belonging
  to nothing — and the consumer started a fresh trace. The outbox row now carries the producing
  trace's W3C `traceparent` (`V17`, null when nothing is being traced) and the relay publishes as a
  continuation of it.
- **Engine spans**: `eventconductor.step-over`, `eventconductor.dispatch-step` and
  `eventconductor.correlate-message`, so a trace shows what the engine was doing rather than only
  the queries it made along the way.
- **Metrics over OTLP** (`OTLP_METRICS_ENABLED`), for deployments that already run a collector.
  Off by default, and it does not turn Prometheus scraping off.

All of it through a `WorkflowTracing` port with a no-op default, wired to Micrometer only when the
host brings a `Tracer` — the engine libraries still run with zero observability dependencies, and
a tracing failure is logged at debug rather than being allowed to fail a workflow.

### Documentation
- The observability reference describes the outbox propagation, the engine's spans and the OTLP
  metrics export; the AI reference gained the definition status, per-link preconditions,
  `restartProcess` and the tracing summary; the IDE guide documents the workflow status in the
  graph's Settings panel and that a new `.ec` is written as YAML.

## [1.0-beta.017] - 2026-08-04

Two questions a definition could not answer before: which route into a step a condition belongs to,
and whether the workflow is meant to be running at all.

### Added
- **A precondition carries its own condition.** `preconditions: [{stepId, expression}]` puts a
  guard on the link rather than on the step, so a step reached from two places can require
  something different of each. A link whose condition is false is not satisfied, so the step
  **waits** — the literal reading of "wait for all of them", chosen over quietly dropping the
  branch, which would let a step run having waited for less than its author wrote. Documented
  including the cost: a condition that never becomes true is a process that never finishes, and one
  the stalled-step gauge cannot see. The step-level `preconditionExpression` is unchanged and still
  skips rather than holds.

### Changed
- **A definition says whether it may run, and the runtime cannot overrule it.** `status: ACTIVE |
  DISABLED | ARCHIVED` in the `.ec` is a floor: an operator can take a workflow out of service, but
  cannot put one into service that its own definition closes — which is what lets a definition live
  in a repository without being live. It replaces the `disabled`/`archived` booleans, which between
  them said what one word says; both are still read, in files and in the database.

### Fixed
- **Process creation ignored a disabled workflow.** Only the cron scheduler checked, so anything
  creating a process directly — the UI, an upstream event, an MCP call — walked straight past a
  workflow that had been taken out of service.
- **A git import silently put back into service anything an operator had disabled**, because the
  file and the runtime wrote the same field and whoever wrote last won. They are stored apart now:
  an import replaces the declaration and leaves the runtime decision alone.
- **The graph editor wrote a field the engine could not read.** Its Status dropdown produced
  `status: DRAFT|ACTIVE|DISABLED|ARCHIVED`, which the schema does not define and the importer's
  parser rejects — so such a file did not merely fail to disable anything, it stopped importing
  altogether. The editor now writes the real status, and the importer adopts the older spellings
  rather than choking on them.

### Plugins — IntelliJ 0.1.2, VS Code 0.1.1
- **Delete (or Backspace) removes the selected node or connection**, and deleting a node clears
  every reference to it — preconditions in either spelling, and the compensation pointer that used
  to be left dangling. Connections are selectable at all for the first time.
- **The animation follows the graph you are editing.** Its paths were derived only when the host
  pushed a value in, so an edit made in the editor left it walking the graph as it was before:
  new nodes on no path, deleted ones still on theirs. Selecting a node no longer restarts a paused
  simulation, and a node with nothing wired to it is not animated as a path of its own.
- Readable arrowheads, no expand button in an editor pane that is already the whole surface, a
  Settings panel whose rows line up with their labels, and a new `.ec` written as YAML rather than
  JSON.

### Migration
- `V15` and `V16` add the definition status columns; both are idempotent and run over a `ddl-auto`
  schema. No action beyond the `flyway repair` that 1.0-beta.016 already called for.

## [1.0-beta.016] - 2026-08-04

Tagged without release notes at the time; written down here after the fact.

### Added
- **Definition version history owned by the engine**, with per-version process statistics (#145),
  and a per-repository git subdirectory plus a stopped/waiting heatmap in the definition viewer
  (#144).
- **Run a stopped process again, two ways.** *Retry from failure* picks it up where it stopped;
  *restart from the beginning* re-runs every step, including the ones that succeeded, with the
  variables the process was created with. Both from the process list, the process detail and MCP,
  and both now accept a CANCELLED process and not only a failed one.

### Fixed
- **The engine's own workers were dropping replies.** The forms engine answering a USER_TASK and
  the rule runtime answering a RULE step still called `streamBridge.send` and discarded the
  boolean — the line that left 3 356 processes stuck. Both now reply through `WorkerReply`, and
  the synchronous-producer default that makes a refusal detectable moved to `shared`, so it
  reaches every module that can answer the engine rather than only those that embed it. The demo
  workers too.
- **`DB_POOL_SIZE` and `DB_CONNECTION_TIMEOUT` did nothing.** Every shipped configuration put the
  Hikari settings under `spring.hikari.*`, a prefix Boot binds nothing from, so every deployment
  ran HikariCP's default of 10 connections whatever the environment said. Moving them inside
  `spring.datasource:` makes the documented values real — **the effective pool changes on deploy**.
- **The stalled-step gauge counted people.** `eventconductor.steps.stalled` counted every live step
  with no deadline, which is what a human task is by design, so any deployment with USER_TASK steps
  reported permanent stalled work and warned about it every minute. Only ACTION and RULE steps —
  the ones a worker owes an answer for — are counted now.
- **The documented upgrade path did not run.** Adopting Flyway over a schema `ddl-auto` had already
  built failed at `V11`, which added columns the entity already declares and dropped columns
  Hibernate never created; the application did not start. Both shapes migrate now, and
  `DdlAutoToFlywayUpgradeTest` runs the whole chain over a Hibernate-built schema.

  :warning: **Action required on databases where `V11` already ran successfully.** Editing an
  applied migration changes its checksum, and Flyway validates checksums at startup: those
  databases need a one-off `flyway repair` before the application will start. Databases that never
  got past `V11` — the broken path this fixes — need nothing.
- Path focus (click and alt+click) works again in the process view of the workflow graph.

## [1.0-beta.015] - 2026-08-03

### Fixed
- **The transactional outbox was not transactional: 71 messages in 642 912 were marked `Sent` and
  never reached the broker.** The relay delivers before marking the row, which is the right order
  and bought nothing, because the send was asynchronous — `StreamBridge.send` returns `true` the
  moment the record is buffered, so a broker that was down still produced a row marked `Sent` and
  a process that never moved again. Producer sends are now synchronous by default, contributed by
  the engine itself (`SynchronousProducerDefaults`) rather than left to each application's YAML,
  and a refused send throws so the row stays `Pending`. Measured cost: **0.6 ms per transition and
  4.4% of peak throughput**. Set `spring.cloud.stream.kafka.default.producer.sync=false` to opt
  out, deliberately.

- **Workers were dropping replies, in the pattern this project teaches.** Every worker here called
  `streamBridge.send(...)` and discarded the `false` it returns on refusal, so a reply the broker
  would not take vanished, the consumer committed the offset anyway, and the task was never
  reported as done. During a 90-second broker outage that lost **3 352 replies and left 3 356
  processes permanently stuck, with no error logged anywhere**. New `WorkerReply` retries and then
  throws, so Kafka redelivers the task — worker handlers must be idempotent, as at-least-once
  delivery always required.

- **A step with no timeout was invisible, not merely un-timed-out.** The deadline scan is an index
  range over the deadline column, so a step without one was never looked at again: if its dispatch
  or its reply was lost, the process stopped forever and nothing reported it. Two changes — the
  `eventconductor.steps.stalled` gauge counts live steps with no deadline that have waited past
  `workflow.stalled-step-after-ms`, and `workflow.default-step-timeout-ms` gives ACTION and RULE
  steps a fallback deadline that hands them to the existing retry path. Off by default; never
  applied to USER_TASK, PROCESS or WAIT_FOR_MESSAGE, whose waiting is unbounded by design.

- **A rollback the database made impossible was treated as a defective event.** Stopping
  PostgreSQL mid-transaction produced `JpaSystemException: Unable to rollback against JDBC
  Connection`, which the classifier did not recognise as retryable, and two process creations were
  dead-lettered for it. Connection-level `SQLException`s are now matched on SQLState — class `08`,
  class `53`, PostgreSQL `57P01`–`57P03` — as well as by type. A constraint violation stays
  non-retryable: retrying that forever is a poison pill.

- **`forms` and `rules` still shipped with Flyway off.** Only the orchestrator had been fixed, so
  both ran the schema `ddl-auto` builds, which has no indexes. Both now default `FLYWAY_ENABLED`
  to `true`. `DB_POOL_SIZE` defaults to 16 across the three apps.

- **One consumer thread per pod meant a deployment could never use more partitions than replicas.**
  `KAFKA_CONCURRENCY` now defaults to 3. Measured on a three-pod cluster with six partitions: four
  consumed, two unread, and no pod anywhere near CPU-bound.

- **PostgreSQL and Redpanda declared no resource requests**, which makes them BestEffort and the
  first pods the kubelet evicts. Scaling the orchestrator from 3 to 6 replicas evicted the broker
  and stopped the engine completely. Both now have requests and limits in the chart.

- **Redpanda's shard count is pinned (`--smp`).** It is written into the data directory as an
  invariant, so a broker rescheduled onto a smaller node refuses to start — permanently — with
  "Decreasing redpanda core count is not allowed". On any cluster with a node autoprovisioner that
  turns a routine reschedule into an outage.

- **Two migrations shared version 11**, which makes Flyway refuse to start and the app die at boot
  with no schema. Both branches had merged green because nothing on the build path reads these
  filenames. A test does now.

### Added
- **A reliability harness** (`modules/workflow-benchmark/k8s/reliability`): a soak driver, seven
  chaos scenarios — pod kill, whole-tier kill, rolling redeploy, broker outage, database outage,
  node drain, and replacing the workflow definition mid-flight — and the invariants that decide
  whether anything was lost. The verdict is computed from the engine's own tables against a count
  the driver writes to the database, because the harness is inside the blast radius.

  Results after the fixes: **zero stuck processes** (3 356 before), a full drain in 144 s (it never
  drained before), zero duplicate step executions across 230 417 dispatches including 44 genuine
  redeliveries, and the definition swap producing exactly two shapes and no hybrids. See the new
  [Reliability guide](https://eventconductor.io/guides/reliability/).

### Fixed
- **Flyway runs by default.** `FLYWAY_ENABLED` defaulted to `false` while `DDL_AUTO` defaulted to
  `update`, so the out-of-the-box standalone app built its schema with Hibernate and never ran the
  migrations — and the migrations are the only place the engine's indexes come from, since
  `ddl-auto=update` emits no index DDL. The default deployment therefore ran every deadline scan,
  outbox claim and message correlation as a sequential scan.

  Enabling it is safe on a schema `ddl-auto` already created: it baselines at V1 and every later
  migration is written with `IF NOT EXISTS`. **Existing installs that override
  `flywayEnabled: false` should turn it back on** — the Helm chart already defaults it to true, so
  this only bites deployments that overrode it or run the app without the chart. Turn Flyway on
  first, confirm the indexes appear, and only then move `ddlAuto` to `validate`.

- **The demo services had the shared-consumer-group defect too.** `content-service` and
  `users-service` used one group for their `upstream` and `outbox` bindings, same as the
  orchestrator did.

- **A consumer group per binding. Sharing one left Kafka partitions with no consumer at all.**
  The orchestrator's two bindings — `upstream` and `outbox` — used the same group, so its members
  had different topic subscriptions. The default range assignor handles that badly: observed on a
  cluster, 12 members held 7 of 12 partitions between them, and the 5 unassigned ones were simply
  never read. Every process whose next event landed there stopped, and the pods sat near idle
  while work piled up.

  It was never visible locally because the suite is short and a rebalance eventually reshuffles
  the gap onto a consumer. It was costing throughput the whole time: DIST-05 goes from ~60 to
  **78–91 PI/s** with nothing changed but the group names.

  Fixed in the standalone app, the distributed harness and the benchmark. Anyone running their own
  orchestrator wiring should check the same thing: a consumer group's members must subscribe to
  the same topics.

- **Indexes are declared on the entities, not only in the migrations.** They only ever existed in
  Flyway, so a schema built by `ddl-auto` had primary keys and nothing else, and every deadline
  scan, outbox claim and correlation lookup became a sequential scan. On a cluster with ~9k live
  step rows that pinned PostgreSQL at 750m of CPU.

  **`ddl-auto=update` still will not create them** — Hibernate's update path emits no index DDL,
  which is worth knowing before relying on it. `create` and `create-drop` do, so the test
  harnesses now exercise the same plan as production. For a real deployment the migrations remain
  the answer, and `spring.jpa.hibernate.ddl-auto=update` is not a substitute for running them.

### Changed
- **The relay is woken by the write instead of finding out on its next poll.** A pod that commits
  an outbox row raises a signal its own relay is waiting on; the poll interval stays as the
  fallback for rows written by other pods, which a pod has no way to hear about directly.

  The poll interval was never a scheduling preference — it was latency added to every step, and a
  transition crosses the relay twice. Measured on the benchmark harness at 40 instances/s, p50 per
  transition:

  | `workflow.outbox-poll-interval-ms` | before | after |
  |---|---|---|
  | 500 (the shipped default) | 508,8 ms | **10,1 ms** |
  | 20 | 28,6 ms | **10,7 ms** |

  Fifty times at the default, and still nearly three times better than the most aggressive polling
  worth running — which also stops mattering, since the interval no longer sets the latency.

  The signal fires **after the commit**, not at the write: raised inside the transaction it would
  wake the relay to look for a row not yet visible, which finds nothing, goes back to waiting, and
  spends the wakeup — leaving exactly the latency it exists to remove, with an extra query on top.
  It carries one permit rather than a count, because the relay drains until empty and only needs
  to know that something arrived.

### Fixed
- **An event that lost an optimistic race is now redelivered instead of disappearing.** The
  rejection was caught, counted, logged as "the event will be redelivered" — and then the handler
  returned normally, the consumer committed its offset, and the event was gone. Nothing redelivered
  it. The log line was simply wrong. A rejection now propagates as
  `ConcurrentProcessAccessException` all the way out of the consumer, which is what actually stops
  the offset from advancing over work that never happened. It is deliberately the one failure that
  is not swallowed: the event is not defective, it just lost a race, so retrying is the right
  answer rather than a log line.

- **An event the engine cannot process is parked instead of vanishing into a log line.** It used
  to be caught inside the event use cases, logged once, and forgotten: never retried, never
  visible, and invisible to anyone not reading that log. Those catches are gone. A failure now
  reaches whoever delivered the event, which is the only place that can decide what to do with it,
  because the answer depends on how it arrived.

  **The policy is retry forever, or park at once — never "retry N times, then give up".** N
  attempts is a guess about how long an outage lasts, and getting the guess wrong drops events
  that would have worked. `EventFailures` decides: only failures known to be about the
  environment — database unreachable, lock not obtained, a lost race — are retryable, and the
  classification is deliberately narrow because being wrong towards parking is the safer
  direction. A parked event can be replayed once someone understands it; an event retried for
  ever is a loop nobody reads.

  Where it parks depends on the topology, because the two have different queues. In `kafka` mode
  it goes to a **dead-letter topic** (`deadLetter` binding), payload untouched so replaying is
  just republishing it on the destination its `x-dead-letter-source` header names, with the
  failure in headers and the process still as the key. In `embedded` mode the outbox table *is*
  the queue, so the resting place is its existing `Error` status — visible in the table, replayed
  by setting the row back to `Pending`. That path also fixes a quieter bug: a failed message was
  left `Pending`, so an event that could never succeed was retried every cycle for ever.

  New counter `eventconductor.events.dead.lettered` — the one that should make somebody look, since
  a retry is the engine coping and a dead letter is the engine giving up. Specs `DIST-12` and
  `E2E-DLQ-01`.

### Changed
- **A Kafka poll batch is committed as one transaction per process, not one per event.** A busy
  batch carries several events for the same process, and collapsing those into a single commit is
  most of the write cost. Measured on DIST-05, three runs: **56,8 / 60,3 / 56,8 PI/s against
  50,8 / 51,0 / 53,7** before — about 12% on wall clock and 20% on the engine-side window.
  Consumers switch to batch mode (`batch-mode: true` on the two orchestrator bindings; turning it
  off falls back to one transaction per event).

  **Per process, not per batch — and that distinction is the whole design.** One transaction for
  the entire batch is the obvious shape and it is a trap: an event that fails inside its own
  participating transaction marks the shared one rollback-only *even when the failure is caught*,
  so every other event in the batch loses the commit it believed it had. The failure that makes
  this concrete is an optimistic conflict, which is precisely what a consumer-group rebalance
  produces — the moment the engine is least settled would be the moment it threw away the most
  work. Measured both ways: the two perform the same, so the batch-wide version buys nothing for
  its blast radius. `BatchTransactionScopeTest` pins the trap; `DIST-12` covers the behaviour.

  Events of a process keep their arrival order, and an event belonging to no process gets a
  transaction of its own so it neither drags others down nor is dragged down by them.
- **No per-process lock in `kafka` mode: exclusivity is inherited from the partition.** Events are
  keyed by process and a consumer group gives each partition to exactly one consumer, so a process
  already has a single writer. `PartitionOwnedProcessLockService` therefore only opens the
  transaction the work commits in; the optimistic version is what guards the rebalance window.

  Measured on DIST-05, three runs each: **44,0 / 46,1 / 50,7 PI/s with the row lock against
  50,8 / 51,0 / 53,7 without** — about 10% on the mean, and a visibly tighter spread, since the
  lock was the part that could wait. The lowest run without it beat the highest run with it.

  **`embedded` mode keeps the row lock**, deliberately: nothing partitions processes across pods
  there, so two of them can still reach the same process, and a version guards a *row* rather than
  a *decision* — two step-overs that read the same state and then write different rows collide on
  no version and would dispatch a step twice.

  That same reasoning left one hole in kafka mode, and it is closed rather than documented away:
  a worker on an older shared module reports back **unkeyed**, so its event can land on a pod that
  does not own the process. `UnkeyedEventRouter` now sends such an event back out with the process
  it belongs to instead of handling it where it landed — one indexed lookup and one extra hop,
  paid only by workers that do not echo the process, and inert outside kafka mode.
- **Operator actions travel as events, so they run on the pod that owns the process.** Pausing,
  resuming, cancelling and retrying (a whole process or one step) used to execute wherever the UI
  click or the MCP call landed — which, under partition ownership, is not the pod that owns the
  process. They are now published keyed by the process: `PauseProcessRequested`,
  `ResumeProcessRequested`, `RetryProcessRequested`, `RetryStepExecutionRequested`, and the
  long-declared but never-used `ProcessCancellationRequested`, which gains a `processId` because a
  process with no business key cannot be addressed by one. An operator action goes through the
  same single writer as everything else instead of being the one path that needs a lock to be safe.

  **In embedded mode nothing changes:** the upstream publisher dispatches in-process, so a UI
  action is still carried out synchronously before the call returns. It is only in `kafka` mode
  that these become routed — and there the MCP tools now answer "requested… query the process to
  see the outcome" rather than claiming the work is done.

  There are no REST endpoints for these operations; the entry points are the UI and MCP.
  Specs `E2E-OPS-01..05`.
- **Optimistic locking on `Process` and `StepExecution`.** Both aggregates now carry a `version`,
  checked on every write (migration `V11`, existing rows backfilled to 0 — a null version is how
  Spring Data recognises a row it has never persisted, so leaving them null would turn updates
  into failed inserts).

  This is the fence for the one hole in ownership. Keying events by process gives each process to
  a single pod, but a consumer group guarantees which consumer is *assigned* a partition, not
  which is still *in flight*: during a rebalance the outgoing pod can be finishing a record the
  incoming one has just been handed. A stale writer's update now matches no row at its version
  and is rejected, rather than quietly overwriting the new owner's work.

  It costs nothing when there is no conflict — no waiting, no lock held, no connection parked —
  which is what makes it able to replace the pessimistic lock rather than sit beside it.

  **Rejections are counted, not just logged**: `eventconductor.process.concurrent.writes.rejected`.
  That metric is the point of this change as much as the safety is. Outside a rebalance it must be
  flat at zero; anything else means something is reaching a process from outside its partition —
  exactly what has to be true before the pessimistic lock can be removed. Specs `E2E-LOCK-01..03`.
- **Events are keyed by process, so a process belongs to one pod.** Every event that concerns a
  process now carries it as the Kafka message key (`DomainEvent.partitionKey()`), so all of a
  process's events hash to the same partition — and a consumer group gives each partition to
  exactly one consumer. Per-process serialization stops being something the engine arranges after
  the fact and becomes a property of how events are addressed.

  **This also fixes ordering, which is a correctness matter rather than a performance one.** On an
  unkeyed topic two events of the same process land on different partitions and are handled
  concurrently by different pods, in whatever order they arrive; the per-process lock serialized
  access but never ordered it. What made that survivable was the terminal-status guards and the
  re-reads inside the lock. Keyed, the order is the order they were produced in.

  Two events that mutate process state carried only a task id and now carry the process too:
  `TaskStatusChanged` (a worker's reply, echoed from the `TaskExecutionRequested` it received) and
  `StepExecutionStatusChanged`. Both keep their previous constructor, which leaves the key null —
  so a third-party worker built against an older shared module still compiles, still deserializes,
  and simply falls back to the unrouted behaviour it has today. Events that write only their own
  independent row (`TaskLogEmitted`, `TaskResourceCreated`) stay unkeyed on purpose: pinning them
  to a partition would cost balance and buy nothing.

  Nothing is removed yet — the per-process lock stays as the safety net, since ownership is only
  a Kafka *assignment* guarantee and a rebalance can still put two pods on one process briefly.
  New spec `DIST-11` verifies the keys by reading the topics, not by trusting that `send` set one.
- **BREAKING (SPI): per-process exclusion is a row lock, not an advisory lock.**
  `ProcessLockService` loses `tryLock`/`unlock` and gains a single
  `runExclusively(processId, action)`. In JPA mode the action now runs in a transaction that opens
  by taking `SELECT … FOR UPDATE` on the process row, and the commit releases it. Anyone who
  implemented this port has to follow; nothing else about the engine's concurrency semantics
  changes.

  The reason is not elegance. An advisory lock is session-scoped, so acquiring it took a
  connection out of the pool and **held it for the whole critical section**, while the work inside
  needed a second one. Two connections per in-flight process made the pool size — not the database
  — the ceiling on concurrency, and past that point the failure was a **wedge, not a slowdown**:
  lock holders waiting for a connection to do the work they held the lock for. New spec `DIST-10`
  pins this down: 40 concurrent processes complete through a 3-connection pool, and restoring the
  two-connection shape exhausts it and stalls the processes outright.

  What else falls out: the stale-lock watchdog is gone, and with it the chance of force-releasing
  exclusivity from an operation still running; `ProcessLocks.lockWithRetry` is gone, because
  waiting is now the database's row-lock queue rather than a sleep-and-retry loop that reopened a
  connection on every attempt; exclusivity is reentrant within a transaction; and the lock key is
  the process id itself rather than a 64-bit fold of its UUID. Waiting is bounded by
  `workflow.process-lock-timeout-seconds` (default 10), applied as a statement timeout, which is
  portable in a way that per-vendor lock-timeout settings are not.

  `UpdateStepExecutionUseCase` drops its own `TransactionTemplate`: exclusivity and the
  transaction are now the same scope, so the inner one only joined the outer.
- **Every pod relays the outbox now — it is no longer a leader-elected singleton.** In `kafka`
  mode one pod drained the whole outbox while the others idled, and since every state transition
  passes through the relay, that put a ceiling on the distributed topology that adding pods could
  not lift. Relays now claim bounded batches with `FOR UPDATE SKIP LOCKED`, so N orchestrators
  drain N disjoint slices with no leader between them. New spec `DIST-09` proves the claims are
  disjoint, non-blocking and complete, against real PostgreSQL.

  The at-least-once contract is unchanged: a batch is claimed, published and marked `Sent` in one
  transaction, publishing still happens *before* the rows are marked, and a crash anywhere in
  between rolls back and releases the locks so another pod redelivers.

  Three related fixes in the same path: the relay **no longer loads the entire pending outbox**
  on every cycle (bounded batch, new `workflow.outbox.batch-size`, default 100) but keeps draining
  until it is empty so a backlog is not paced by the poll interval; per-message logging drops from
  `INFO` to `DEBUG`; and `workflow.outbox-poll-interval-ms` **defaults to 500 ms instead of
  5000** — it used to add up to five seconds of idle latency to every step hop in `kafka` mode,
  and the published DIST-05 throughput baseline was only ever reachable by overriding it.
  Migration `V10` indexes `(status, timestamp)`, which the claim's ordering needs.

  The **embedded** relay deliberately keeps its leader lock: its "delivery" is the engine running
  a step synchronously, taking the process lock and its own connections, and holding row locks and
  a transaction across all of that would mean long transactions and a plausible deadlock against
  the very work being dispatched. It does take the bounded fetch and the log-level fix.

  The relay's old advisory lock survives as a **shared** gate that every relay holds while
  draining: shared holders do not block each other, so this costs nothing, but a single exclusive
  holder still freezes every relay at once — the deterministic crash window DIST-02 and DIST-08
  are built on.
- **An arriving message finds its waiting steps by index.** A live `WAIT_FOR_MESSAGE` step now
  stores the subscription it represents — `awaiting_message_name` and `awaiting_correlation_key`
  — so correlating a `MessageReceived` is a lookup on those two columns instead of a walk over
  every step waiting anywhere in the engine, loading each one's process and evaluating its JEXL
  expression. Indexing the message name alone would not have helped: the case that hurts is many
  processes parked on the *same* message, where the key is the only selective part.

  **The correlation contract is unchanged**, and that is what most of the work went into. The key
  derives from process variables, and those move while a step waits — a parallel branch can write
  the very variable the expression reads. Evaluating on arrival made that free; storing it does
  not, so both paths that update process variables now rearm the subscriptions of that one
  process (`MessageSubscriptionService`), writing only the keys that actually moved. A message
  still correlates against the process as it is *now*. Spec `E2E-MSG-06` covers it. Fail-closed
  survives too: an expression that will not evaluate stores a null key, and null matches nothing.
  `CompleteMessageStepHandler` still re-checks the correlation against the live process under the
  process lock — the query is the filter, that check remains the decision.

  Steps already waiting when this version is deployed are armed at the next boot by
  `InFlightStepRearmRunner` (which also covers the deadline below). Migration `V9` adds the
  columns and `idx_step_exec_awaiting_message`.
- **The scheduler no longer walks every live step to find the due ones.** Each step execution now
  carries a **materialised deadline** (`deadline_at`) — a `TIMER`'s due moment or a step's timeout
  — armed when the step starts, from the `startedAt`, variables and step JSON that are frozen at
  that instant. The scheduler asks for `deadline_at <= now` over a new index instead of loading
  every PENDING/RUNNING step and re-evaluating each one on every tick. The cost of a tick now
  tracks *what is due* — normally nothing — rather than *what is waiting*, which is what the
  engine's own use case is made of: a check-in reminder is a `TIMER` sitting PENDING for weeks,
  and it used to be re-examined every ten seconds for all of them.

  The deadline is derived state, so it is recomputed by every path that moves the clock;
  `withDeadlineAt` is suppressed on the aggregate so it cannot be set on its own, and pause/resume
  (which shifts `startedAt` by the pause duration) moves both together. Steps already in flight
  when this version is deployed are armed at the next boot by `InFlightStepRearmRunner`, which
  recomputes them from the state they already carry — one query at startup, idempotent, a no-op
  from then on. Migration `V8` adds the column and `idx_step_exec_deadline`.

  No behaviour change, with one millisecond-scale exception: a step timeout falling exactly on the
  tick now fires on that tick instead of the next, matching what `TIMER` already did.

### Fixed
- **Timer and timeout checks no longer load every live step in the system.** `CheckTimerUseCase`
  and `CheckTimeoutUseCase` listed *all* PENDING/RUNNING step executions and filtered them by
  process in memory. Because the scheduler scan fans out one check event per due process, a
  single scan tick that found N due processes triggered N full loads of the live-step table, on
  top of its own. Both now query only the process they were commanded for, through a new
  `StepExecutionRepository.findPendingOrRunningByProcessId(processId)`. The cost matters most on
  the workloads the engine is built for — long waits, where tens of thousands of `TIMER` steps
  sit PENDING for weeks. New composite index `idx_step_exec_process_status` on
  `step_execution_entity (process_id, status)` replaces the process-only index it subsumes
  (migration `V7`). No behaviour change.

## [1.0-beta.014] - 2026-08-01

### Added
- **IDE plugins for VS Code and IntelliJ IDEA.** New editor plugins (under `plugins/`) open a
  workflow definition as an **interactive graph** or as plain **YAML/JSON**, both views editing the
  same file, with schema validation, and they embed the exact graph web component the app renders.
  VS Code ships a custom editor (graph by default, *Show YAML/JSON side-by-side*); IntelliJ
  (2024.2+) ships a split graph/text editor via JCEF. Published to the VS Code and JetBrains
  marketplaces. See [IDE Plugins](/guides/ide-plugins/).
- **`.ec` — a first-class workflow-definition extension.** An `.ec` file holds a definition as
  **JSON or YAML** (detected from the content and preserved on save). The git import and the
  classpath importer now read `.ec` alongside `.json` / `.yaml` / `.yml`.
- **JOIN gains an AND/XOR type.** A `JOIN` now carries a `joinType`: **`AND`** (default) is a
  synchronizing join that waits for all incoming branches; **`XOR`** is an exclusive join that
  proceeds as soon as any one completes. Null/absent = `AND`, so existing definitions are
  unaffected. The precondition check honours it (all-match for AND, any-match for XOR).
- **Live process state on the in-app graphs (read-only monitoring).** The workflow-definition view
  badges each node with how many live process instances currently sit on it; the process view gains
  a *Diagram* tab that shows the graph with the active step highlighted and the parts not yet
  reached dimmed. Driven by a new `overlay` property on the graph component.
- **Workflow graph editor — major UX pass.** Zoom/pan with fit-to-view and a minimap; dark-mode
  support outside Lumo (for the IDE webviews); BPMN-style event/gateway shapes with an
  exclusive-gateway (`×`) glyph for XOR joins; a token-flow simulation that dwells on long-running
  steps and, on an AND-join, lights up all its incoming branches to show it synchronising;
  node-avoiding, non-overlapping, shape-fitting edge routing; and drawing precondition lines by
  Shift+drag. The same built bundle is reused by both IDE plugins.
- **Whole-process saga rollback in reverse execution order.** When any step fails or times out
  after exhausting its retries, the engine now compensates **every executed compensable step**
  (completed steps plus the one that just failed) — not only the failed step's own
  compensation — running them **sequentially, in reverse execution order**: the latest-executed
  step is undone first, and each compensation starts only once the previous one completes. The
  next compensation is derived purely from persisted step-execution state (new
  `CompensationService`), so it is idempotent under redelivery and across restarts. A single
  failed compensable step is just the degenerate case of this cascade. See the new
  `COMPENSATED` terminal state under Changed.
- **Git reload webhook: multiple providers, targeted reload and pruning.** The
  `POST /{engine}/webhooks/{provider}` endpoint (workflow, forms and rule engines) now accepts
  `github`, `gitlab`, `bitbucket` and `generic` (`/github` keeps its behaviour), each
  authenticated with the configured `webhook-secret` — GitHub/Bitbucket HMAC-SHA256
  (`X-Hub-Signature-256`/`X-Hub-Signature`), GitLab (`X-Gitlab-Token`) and generic
  (`X-Webhook-Token`) tokens; a blank secret skips verification. The push payload is parsed to
  reload **only the repository and branch that changed** (an unmatched push is acknowledged and
  ignored; an unparseable payload falls back to reloading everything). Shared, reusable helpers
  live in a new `io.mateu.workflow.webhook` package. See pruning under Changed.
- **Workflow graph editor: multiple incoming preconditions per step.** The graph now renders
  and edits several `preconditionStepIds` into a single step (one edge per precondition, a
  multi-select editor) — the engine already honoured them; only the editor had modelled a
  single incoming edge.
- **Workflow graph editor: restyled, more expressive SVG.** The graph is redrawn in a richer
  visual language on the same Lit + ELK stack: per-type node cards with a corner glyph and an
  uppercase caption (`→ topic`, `👤 form`, `ƒ rule`, `⨝ JOIN`, `✉→ message`, …), dashed
  `FORK`/`JOIN` gateways, orthogonal rounded edges with arrowheads, a themeable palette
  (`--ec-*` custom properties, with a Lumo dark-mode mapping), and a step's
  `preconditionExpression` guard shown as a chip on its incoming edge.

### Changed
- **At most one `START` per workflow.** More than one `START` step is now rejected at validation.
  Multiple `END` steps remain valid — a flow may finish through several distinct outcomes.
- **Gateway-model guidance (warnings, not errors).** The validator now logs non-fatal warnings
  nudging a multi-input step toward a `JOIN` (with explicit AND/XOR semantics) and a multi-output
  step toward a `FORK`. Compensation anchors are excluded and conditional (guarded) splits stay
  allowed; it never blocks a definition.
- **BREAKING: a fully compensated process ends `COMPENSATED`, not `ERROR`.** A failed process
  that runs its saga rollback to completion now reaches the new terminal
  `ProcessStatus.COMPENSATED` instead of remaining `ERROR`; if a compensation itself fails
  after its retries, the chain halts and the process stays `ERROR`. `COMPENSATED` is a sticky
  terminal failure state (like `ERROR`), distinguished by whether the side effects were undone.
  Consumers, queries and dashboards that treat `ERROR` as the only failure terminal — and a
  parent `PROCESS` step, which now also errors on a `COMPENSATED` child — should account for
  the new state.
- **BREAKING: the git reload webhook reloads a subset and prunes removed definitions.**
  Previously every webhook call re-imported **all** configured repositories and only
  added/updated definitions. It now reloads only the repository and branch named in the push,
  and definitions that were removed from a repo are **pruned** — workflow definitions are
  archived (`ARCHIVED`), forms and rules are deleted (git-imported definitions only, never
  classpath or hand-authored ones; tracked per running instance). Only definitions with an
  explicit `id` are prune-tracked.

## [1.0-beta.013] - 2026-07-31

Cumulative since `1.0-beta.010` — releases `1.0-beta.011` and `1.0-beta.012` were cut
without changelog sections, so their contents are included below.

### Added
- **Pause/play for processes and workflow definitions.** New `ProcessStatus.PAUSED`:
  `PauseProcessUseCase` pauses a `PENDING`/`RUNNING` process and `ResumeProcessUseCase`
  puts it back to `RUNNING`. Pause freezes the frontier, not in-flight work — running
  workers finish and their reports are accepted (steps complete, variables merge), and
  messages still complete `WAIT_FOR_MESSAGE` steps — but successors do not start until
  resume. Clocks freeze too: timeout and TIMER scanning skip paused processes and, on
  resume, every non-terminal started step's `startedAt` is shifted forward by the pause
  duration (recorded in the new `Process.pausedAt`), so step timeouts and timer
  due-moments resume where they left off; blocking-error handling is deferred the same
  way, and cancelling from `PAUSED` works. At the definition level, a new runtime
  `paused` flag (orthogonal to the `DRAFT`/`ACTIVE`/... lifecycle; in the schema as
  nullable boolean, default `false`, so exports round-trip): `PauseWorkflowUseCase` sets
  it and pauses all the definition's `PENDING`/`RUNNING` processes, while new instances —
  cron occurrences included — are still accepted and created **born-`PAUSED`**;
  `ResumeWorkflowUseCase` clears it and resumes all its `PAUSED` processes. Surface:
  **Pause**/**Resume** toolbar actions on the process detail and on the definition detail
  (plus a **Paused** row), and four MCP tools — `pauseProcess`, `resumeProcess`,
  `pauseWorkflow`, `resumeWorkflow`. Flyway migration V6 in the orchestrator app
  (`process_entity.paused_at`, `workflow_definition_entity.paused`).
- **`START` step type — explicit workflow entry points.** A no-worker node that completes
  instantly at process creation, fanning the flow out to its successors. A `START` must have
  no preconditions, and declaring several gives the process concurrent entry branches. Every
  flow must now enter through a `START` or a `WAIT_FOR_MESSAGE` (see the roots rule under
  Changed).
- **`FORK` and `JOIN` are now implemented, on multi-preconditions.** Steps gain
  `preconditionStepIds` (array): ALL the listed steps must complete before the step starts;
  the singular `preconditionStepId` remains valid (the plural wins when both are set). `FORK`
  and `JOIN` are no-worker nodes that complete instantly — `FORK` is the explicit fan-out
  (all its successors start concurrently when it completes), and `JOIN`'s barrier is exactly
  its multiple preconditions (the converge point of parallel branches). Precondition-cycle
  detection is now a DFS over the multi-edge graph. The Maven plugin emits a build-time
  warning (never a failure) when a `JOIN` waits directly on a guarded step — if the guard is
  false the join never fires and the flow beyond it is cancelled.
- **`PROCESS` step type — child workflows are now implemented.** A `PROCESS` step (required
  `childWorkflowDefinitionId`, which must differ from the workflow's own id) starts a child
  process carrying ALL parent variables under the deterministic businessKey
  `parent:<stepExecutionId>` — idempotent, duplicate creation events are deduped. The parent
  step waits `PENDING`; when the child completes, the parent step completes and copies back
  only the child variables named in the new `outputVariables` step field (absent/empty =
  none); a child ending `ERROR` or `CANCELLED` puts the parent step in `ERROR` (normal
  retry/compensation pipeline), and `timeout` bounds the wait. `Process` gains
  `parentStepExecutionId` (Flyway migration V5 in the orchestrator app). Cancellation
  propagates parent→child: a parent `PROCESS` step ending `CANCELLED`, `ERROR` or `TIMEOUT`
  (retries exhausted) cancels a still-running child, cascading to grandchildren; while
  retries remain the child keeps running and a retried step re-attaches to it through the
  deterministic business key.
- **Graph and build-time validation support for the new model.** The workflow graph renders
  multi-precondition edges and `START`/`FORK`/`JOIN` nodes, and the Maven plugin's
  `SpecValidator` mirrors all the new invariants (roots rule, START-without-preconditions,
  plural precondition references, multi-edge DFS cycle detection, the PROCESS child id).
- **`SEND_MESSAGE` step type — fire-and-forget in-engine messaging.** The throw side of
  `WAIT_FOR_MESSAGE`: on start the engine evaluates the step's `correlationExpression` (JEXL,
  same context as preconditions), emits a `MessageReceived(messageName, correlationKey,
  variables)` through the outbox and completes the step immediately — no worker, no `ACTION`
  step needed for process-to-process signaling. The new optional `messageVariables` field
  (array of process-variable names) selects which variables the outgoing message carries;
  empty or absent means none — process state is never sent implicitly. Delivery is not
  acknowledged and a message matching no waiting process is discarded (not buffered). A
  missing `messageName`/`correlationExpression` or an unevaluable correlation key puts the
  step in `ERROR` (fail loud, normal retry/compensation pipeline) — deliberately not the
  silent fail-closed of precondition guards. The Maven plugin's `SpecValidator` now also
  checks `correlationExpression` JEXL syntax at build time.
- **`message-received` deliverable via the Kafka `upstream` topic.** `MessageReceived` is now a
  registered `DomainEvent` subtype (`"type": "message-received"`), so external producers can
  resume waiting `WAIT_FOR_MESSAGE` steps by publishing raw JSON to `upstream` — previously
  only REST (`POST /workflow/api/messages`), the MCP `sendMessage` tool or the Java API could.
- **Engine observability — metrics parity across all engines.** The Micrometer metrics pattern
  that already existed in the workflow engine (an `application/out` port with no-op defaults, a
  Micrometer implementation in `autoconfigure`, and an autoconfiguration guarded on a
  `MeterRegistry` bean) has been mirrored into the other engines. Metrics stay inert unless the
  host application provides a `MeterRegistry` (e.g. via Spring Boot Actuator), so libraries still
  run with zero observability dependencies.
  - **forms-engine** (`FormsMetrics`): `eventconductor.forms.task.created`,
    `eventconductor.forms.task.completed`, `eventconductor.forms.task.cancelled`,
    `eventconductor.forms.task.duration`, `eventconductor.forms.imported`.
  - **rule-engine** (`RuleCatalogMetrics`): `eventconductor.rule.catalog.saved`,
    `eventconductor.rule.catalog.deleted`, `eventconductor.rule.catalog.imported`,
    `eventconductor.rule.catalog.served`.
  - **rule-runtime** (`RuleRuntimeMetrics`): `eventconductor.rule.evaluation.count`,
    `eventconductor.rule.evaluation.duration`, `eventconductor.rule.evaluation.cache`. The
    runtime keeps working as a plain (non-Spring) library — the metrics port defaults to a no-op
    via overloaded constructors.
- **Distributed tracing (OpenTelemetry over OTLP).** The `orchestrator`, `forms` and `rule`
  standalone apps now ship `micrometer-tracing-bridge-otel` + `opentelemetry-exporter-otlp` and
  expose `management.tracing` / `management.otlp.tracing` configuration. Tracing is **off by
  default** (`TRACING_SAMPLING=0.0`); set `TRACING_SAMPLING` and `OTLP_TRACING_ENDPOINT` to emit
  spans. Because it is enabled at the app layer, HTTP, Kafka (Spring Cloud Stream) and JDBC calls
  are auto-instrumented and trace context propagates across the engines' async boundaries without
  any engine-code changes — consistent with the metrics' "optional, host-activated" design.
- **Observability docs** — the docs site gains a dedicated Reference → Observability page
  (`doc/src/content/docs/reference/observability.md`) covering the metrics of every engine
  (workflow, forms, rule catalog, rule runtime) plus a Distributed tracing section (how to
  enable Prometheus scraping and OTLP tracing); the Configuration reference keeps a short
  pointer to it.
- **Boot without the database and resume when it appears.** `DbLockDialectFactory` was the only
  startup-time database access left: it now falls back to inferring the lock dialect from the
  JDBC url when the database is unreachable (the pollers already retry every tick), so an
  orchestrator configured for resilience (lazy pool, `ddl-auto: none`, explicit dialect) boots
  in seconds with PostgreSQL down, and a process parked mid-flight with pending outbox rows
  completes once the database returns. Proven by a new distributed chaos test (DIST-08) that
  pauses/resumes PostgreSQL with `docker pause`, like the Kafka chaos tests.
- **REST endpoint to deliver messages to `MESSAGE` steps.** `POST /workflow/api/messages`
  publishes a `MessageReceived` through the same upstream surface as Kafka, the embedded
  publisher and the `sendMessage` MCP tool, so webhooks and SaaS callbacks that cannot produce
  to Kafka can resume waiting `MESSAGE` steps. Fire-and-forget (`202 Accepted`), with an
  optional `X-Api-Key` guard configured via `workflow.message-api.api-key`.
- **Read-only workflow definition detail view with graph.** Selecting a definition in the CRUD
  now opens a dedicated `WorkflowDefinitionDetailView` (the "view" action) instead of the
  editor: name as the title, lifecycle status as a header badge, a compact property list and a
  read-only ELK graph side by side, with the steps as a full-width band below. The editor
  layouts were tidied (5-column definition grid; the Step form's Main / Precondition /
  Execution / Reliability sections sit side by side), a `PROCESS` step can no longer pick the
  workflow it belongs to as its child, and the graph component gains a read-only mode (toolbar
  and node-detail panel hidden, capped height with a full-screen expand button).
- **Lifecycle actions on the detail view + Export YAML.** The read-only detail view now carries
  the full lifecycle toolbar (*Promote to production*, *Create working copy*, *Disable*,
  *Enable*, *Reactivate*, *Archive*) with the same visibility rules as before, so an `ACTIVE`
  definition can again be disabled or copied from the UI. Any `DRAFT` is now promotable (a
  standalone draft is activated in place), and *Export YAML* downloads the definition in the
  exact shape the git/classpath importers read back.
- **Definition-level guardrails against runaway loops.** `WorkflowDefinition.checkInvariants()`
  now rejects precondition cycles (a step waits for its `preconditionStepId` to complete, so a
  cycle deadlocks; the error names the cycle), and the model and JSON schema gain per-step
  execution caps — `Step.maxSuccessfulExecutions` and
  `WorkflowDefinition.defaultMaxStepExecutions` (`0` = inherit/unbounded) — carried through
  working copies, imports and persistence, to be enforced when step re-execution lands.

### Changed
- **BREAKING: the execution model is now pure dataflow.** A step starts when it is `CREATED`,
  ALL its preconditions have `COMPLETED` and its `preconditionExpression` is truthy — and
  every eligible step starts **concurrently**. The old scheduling semantics are gone: array
  order no longer matters, an active step no longer serializes independent chains, and
  `parallel: true` no longer opts into concurrency — the flag is **deprecated and ignored**
  (it still deserializes, so persisted stepJson and old files keep loading, but it has no
  effect). Parallelism is expressed structurally: shared preconditions fan out (`FORK` makes
  it explicit), multiple preconditions form a barrier (`JOIN`).
- **BREAKING: roots rule — every flow must enter through a `START` or `WAIT_FOR_MESSAGE`.**
  A step with no preconditions must be one of those two types; definitions violating this are
  rejected at load (and by the Maven plugin at build time). Migration: add one `START` step
  and point your old first steps at it; anchor compensation steps to the step they compensate
  with `"preconditionExpression": "false"` (the compensation pipeline starts them directly,
  ignoring the guard).
- **BREAKING: `MESSAGE` step type renamed to `WAIT_FOR_MESSAGE`, and `correlationExpression`
  is now required on both message step types.** New or reimported definitions must use the
  new name and declare `correlationExpression` explicitly — the old defaults-to-`businessKey`
  behavior is gone; add `"correlationExpression": "businessKey"` to keep it. A legacy
  deserialization alias keeps old persisted stepJson and definition files loading (`MESSAGE`
  maps to `WAIT_FOR_MESSAGE`, and those legacy steps retain the businessKey fallback), so
  in-flight processes survive the upgrade. To support the idiom, `businessKey` is now seeded
  as a plain variable into every JEXL evaluation context (correlation **and** precondition
  expressions) — property access such as `process.businessKey` was never evaluable, because
  the JEXL engine deliberately runs with `RESTRICTED` permissions on untrusted expressions.
- **Upgraded Mateu to `3.0-alpha.271`.** `3.0-alpha.271` is a breaking release that removed the
  UI CRUD API (`CrudRepository`, `CrudAdapter`, `CrudEditorForm`, `CrudCreationForm`,
  `ListingBackend`, the `core.infra.declarative.Listing` base and `AutoNamedView`) and split
  `Searchable` into a marker interface plus a new `SearchableText`. The admin-UI layer of all
  engines was migrated:
  - `CrudRepository` → `CrudStore` (the method set is unchanged) across ~24 ports/pages/adapters.
  - Pages whose detail view differs from the row (`Processes` → `SimpleProcessViewModel`,
    `WorkflowDefinitions` → `WorkflowDefinitionDetailView`) and the read-only `Tasks` listing now
    extend `Crud<View, …>` directly instead of `AutoCrud`/`FilteredAutoCrud` (which pin
    `View = Row`), because `Navigable.view()` is now generically typed.
  - `rule-engine` was pinned to Mateu `3.0-alpha.222`; it now tracks `${mateu.version}` like the
    rest of the reactor.
  - In the demo services (booking, content, control-plane, shell, users) the `CrudAdapter` layer
    was dissolved into the crud itself: every crud now implements the whole lifecycle
    (`search(SearchRequest)`, `view`, `edit`, `creationForm`, `save`, `create`, `deleteAllById`)
    in a single `Crud`/`AutoCrud`/`FilteredAutoCrud` subclass, and the demo `*CrudAdapter`
    classes were deleted. The workflow engine keeps its adapters (`SimpleProcessCrudAdapter`,
    `StepExecutionsCrudAdapter` and the process child-crud adapters) as collaborators of the
    migrated pages.
  - Testbench UI apps declare `spring-boot-starter-webmvc` explicitly: the Mateu MVC annotation
    processor now generates SSE-capable controllers and the engines only carry the starter as
    `optional`.
  - Everything builds against the released `3.0-alpha.271` — the engine reactor and the
    standalone demo and testbench apps (which have their own poms outside the reactor) alike.
- **The Workflow Definitions admin page is now read-only** (list + rich detail view). Definitions
  are authored as YAML and loaded from the classpath, Git or the database, and were never created
  or edited from this page; the write actions are disabled rather than reimplemented on the new
  API.

### Removed
- Dead `ProcessCrudAdapter` (superseded by `SimpleProcessCrudAdapter`; only referenced by an
  unused import) was deleted as part of the Mateu 271 migration.

### Fixed
- **`END` no longer records co-eligible sibling steps as `COMPLETED` without running them.**
  When an `END` became eligible in the same transition as another executable step, that step
  was silently marked `COMPLETED` even though it never ran; it is now `CANCELLED` like every
  other in-flight step the `END` terminates.
- **`MessageReceived` was missing from `DomainEvent`'s `@JsonSubTypes`**, so a raw
  `message-received` event published on the Kafka `upstream` topic could not be deserialized.
  It is now registered as `message-received`.
- **Startup failure on databases with existing workflow definitions**: the new NOT NULL
  `default_max_step_executions` column could not be added by `ddl-auto=update` (Postgres rejects
  it without a default). `@ColumnDefault("0")` fixes Hibernate-managed schemas and a V4 Flyway
  migration covers Flyway-managed deployments; `0` = unbounded.
- **Process detail view**: explicit tab names keep *steps*, *log*, *errors* and *resources* as
  separate tabs (consecutive bare `@Tab` fields now merge into one tab in Mateu), and
  `CreateProcessForm` marks the form clean on create — creating *is* the save, so no
  "save before leaving?" prompt.
- **Workflow definition editor**: removed the backward-compatible `WorkflowDefinition`/`Step`
  constructors that made Mateu's `ReflectionInstanceFactory` build empty objects on save
  (`name=null`, `steps=[]`), and the precondition/compensation step lookups now exclude the step
  being edited, so a step can no longer be offered as its own precondition or compensation.

## [1.0-beta.010] - 2026-07-24

### Fixed
- **Kafka broker resilience.**
  - Corrected the default Kafka broker address to `localhost:9092` (was a `9192` typo), so
    a standalone app started from the IDE without `KAFKA_BROKERS` set connects to the local
    dev broker instead of rebootstrapping in an endless loop.
  - Standalone apps now **boot gracefully when the broker is unavailable at startup**. The
    Spring Cloud Stream binder's provisioning/admin timeouts are bounded and binding retry
    is enabled, so the context no longer blocks ~2 minutes (and loses its AdminClient) — it
    starts promptly and binds its consumers as soon as the broker is up.

### Added
- **Distributed chaos tests for Kafka broker outages** (`workflow-dist-e2e`): a process
  recovers when the broker disappears mid-flight and returns — driven by the transactional
  outbox (DIST-06) — and the orchestrator boots and processes normally when the broker is
  unavailable at startup and later returns (DIST-07).

## [1.0-beta.009] - 2026-07-23

### Added
- **Workflow definition lifecycle management** in the admin UI. Definitions move
  through `DRAFT` → `ACTIVE` → `DISABLED` → `ARCHIVED` with per-status toolbar
  actions: *Promote to production* (working copies only), *Create working copy*,
  *Disable*/*Enable*, *Archive* and *Reactivate*. An `ACTIVE` definition is
  read-only (edited through a working copy) and must be disabled before it can be
  archived; *Reactivate* returns an archived definition to `DRAFT`. New
  definitions are created as `DRAFT` and the status is never editable. Documented
  with a state diagram in `/guides/workflow-definitions`.
- EventConductor now **owns the workflow graph component** (moved out of mateu),
  served as a self-contained web component from the engine jar.

### Changed
- **Migrated to Spring Boot 4** (from 3.5): starter/autoconfig relocations,
  Jackson 3, Spring Cloud 2025.1, Spring AI 2.0 and networknt
  json-schema-validator 3.0.
- Adopted **mateu 3.0-alpha.263** (new `CrudStore` API). This brings the UI
  behaviour the lifecycle work relies on: the top navigation renders as a Vaadin
  menu-bar, an intermediate menu route (e.g. `/workflow`) shows a section index
  instead of "Not found", and the built-in *Edit* action is hidden on `ACTIVE`
  definitions.
- Coordinated **gRPC 1.83.0 + protobuf 4.35.1** bump; commons-jexl3 3.7.0; and
  Spring Cloud dependency updates.

## [1.0-beta.008] - 2026-07-17

### Added
- `workflow-maven-plugin`: a Maven plugin (goal `eventconductor:validate`, bound
  to `process-resources`) that validates workflow, form and rule definitions
  (JSON/YAML) against the engine's published specifications at build time and
  fails the build on any violation. It bundles the canonical schemas straight
  from the sibling engine modules so it can never drift, and adds the semantic
  checks a schema cannot express: workflow duplicate/dangling/self-referencing
  step references, cron-expression validity and JEXL parseability of
  preconditions; decision-table row arity and JEXL parseability of rule
  expressions. Configurable directories, per-type toggles, `failOnError`,
  `failOnMissing` and `skip`.

## [1.0-beta.007] - 2026-07-16

### Added
- `RULE` step type backed by a new rule-engine catalog and embeddable
  rule-runtime: a step references a `ruleId` and the engine dispatches it for
  evaluation.
- Forms **Tasks v2**: the pending-tasks listing renders the completion form
  inline in each row, with an optimized query behind it.
- `TIMER` step type: durably pauses a process for an ISO 8601 duration
  (`duration: "PT72H"`) or until an absolute date taken from a process variable
  (`untilVariable`), fired by the timeout scheduler in both memory and JPA modes.
- `MESSAGE` step type with correlation: a step waits (durably, dispatching no
  task) for a `MessageReceived` correlated by the process `businessKey` or a
  `correlationExpression`; the message variables merge into the process.
- Cron-scheduled process starts: a definition can declare a `cronExpression`
  and the engine creates instances at each occurrence with deterministic
  business keys so multiple pods never duplicate an occurrence. New
  `workflow.cron-scan-interval-ms` and `workflow.cron-enabled` properties.
- Built-in process analytics (`ProcessAnalyticsService`): per definition and
  time window, instance counts by status, completion/error/cancellation rates,
  throughput per day and average/p95 durations per process and per step with a
  bottleneck flag — in all deployment modes. Surfaced in an **Analytics** UI
  page and the `getWorkflowAnalytics` / `findBottleneck` MCP tools. Step
  executions record `finishedAt` on terminal status (Flyway `V3`).
- Public test specification ([TESTING.md](./TESTING.md)) and the matching
  suites: an embedded/JPA end-to-end suite (`workflow-e2e`) covering
  orchestration semantics, failure handling, timers, message correlation,
  cron starts, idempotency, the JEXL sandbox and analytics; a JPA durability
  suite driving the real outbox relay and JDBC advisory locks on H2; a
  single-JVM crash-recovery test; and a Docker-gated distributed suite
  (`workflow-dist-e2e`, `dist-e2e` profile) over real Kafka + PostgreSQL via
  Testcontainers — distributed happy path, crash recovery, two-pod dispatch
  exclusivity, worker-crash redelivery and a 500-instance load smoke.

### Changed
- Bumped the Mateu UI dependency to `3.0-alpha.243` and centralized it as a
  `mateu.version` property.

### Fixed
- A process whose step exhausted its retries is now reported as `ERROR`
  instead of being falsely marked `COMPLETED`, and successors of a failed
  step no longer run.
- Precondition (JEXL) expressions are evaluated in a sandbox
  (`JexlPermissions.RESTRICTED`, blocking reflection and system access) and
  now fail closed — an evaluation error means the guarded step does not run.
- Outbox relays publish before marking a message `Sent` (at-least-once);
  messages that cannot be loaded are parked as `Error` rather than retried
  forever, and message types are validated against an `io.mateu.*` allowlist.
- Process creation deduplicates by `businessKey`, so a redelivered creation
  event no longer creates a duplicate process.
- Cancellation marks the process `CANCELLED` first so the orchestration loop
  cannot dispatch new steps mid-cancellation, and late worker reports for
  steps already in a terminal state are ignored.
- Step timeouts now fire in memory-persistence mode, not only in JPA mode.
- Definition validation rejects duplicate step ids and dangling
  `preconditionStepId` / `compensationStepId` references.
- Relay and scheduler threads are daemon threads with configurable poll
  intervals.

## [1.0-beta.006] - 2026-07-02

### Added
- Spring Boot Actuator with Prometheus, health, and info endpoints in
  `workflow-engine` and `forms-engine`.
- Custom Micrometer metrics for processes by status, step executions and
  retries.
- Spring Security with HTTP Basic on REST endpoints, configurable via
  application properties. Actuator health/info remain public.
- Flyway migrations for the workflow and forms schemas. Default `ddl-auto`
  is now `validate` in production profiles.
- Logstash-encoder structured JSON logging via `application-prod.yaml`.
- LICENSE (MIT), SECURITY.md, CONTRIBUTING.md, CODE_OF_CONDUCT.md and
  CHANGELOG.md.
- Dependabot configuration for Maven, GitHub Actions, Docker and npm.
- Build status, CodeQL and license badges in the README.
- Helm chart hardening: external secrets, NetworkPolicy, PodDisruptionBudget,
  Ingress template and Actuator-based probes.
- New PR CI workflow that runs `mvn verify` (unit + integration tests +
  JaCoCo coverage check) and Trivy container scans.
- Renamed misspelled `buid-and-publish.yml` to `build-and-publish.yml` and
  enabled running the test suite during release builds.

### Changed
- `workflow.mode` now defaults to `embedded` (previously `kafka`), mirroring
  `workflow.persistence` which defaults to `memory`. Apps start fully
  in-process with no external dependencies and opt into JPA/Kafka as they
  scale. The standalone distributed apps set `kafka`/`jpa` explicitly.
- Bumped the Mateu UI dependency to `3.0-alpha.222`.
- Dockerfiles run as a non-root `app` user (UID 10001).
- `docker-compose.yml` split into `docker-compose.dev.yml` (with default
  passwords) and `docker-compose.yml` (with required env vars).

### Fixed
- Quote the reserved SQL column `values` in `FormExecutionEntity` so schema
  creation succeeds on H2 and PostgreSQL.

### Security
- All REST endpoints in the orchestrator and forms standalone apps now
  require authentication by default.
- Bumped Eclipse JGit to `6.10.1.202505221210-r` to fix the XXE vulnerability
  CVE-2025-4949 (GHSA-vrpq-qp53-qv56).

## [Earlier]

EventConductor pre-1.0 snapshots. See the `git log` for individual commits.
