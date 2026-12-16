#set( $d = '$' )
#set( $h = '##' )
# ${artifactId}

An [EventConductor](https://github.com/miguelperezcolom/eventconductor) worker on **${framework}**. It runs no
engine: it asks an engine for the tasks of its topics over HTTP (`worker-remote`), runs them with its
handlers and answers. Start as many as you like: they share the work.

${h} Run it

```bash
export EVENTCONDUCTOR_URL=https://your-engine     # default http://localhost:8080
export EVENTCONDUCTOR_WORKER_KEY=…                # one of the engine's workflow.workers.http.api-keys
#if( $framework == 'spring-boot' )
mvn spring-boot:run                               # or: mvn package && java -jar target/${artifactId}-${version}.jar
#elseif( $framework == 'micronaut' )
mvn mn:run                                        # or: mvn package && java -jar target/${artifactId}-${version}.jar
#elseif( $framework == 'quarkus' )
mvn quarkus:dev                                   # or: mvn package && java -jar target/quarkus-app/quarkus-run.jar
#else
mvn package && java -jar target/${artifactId}-${version}.jar
#end
```

It logs `EventConductor remote worker serves [${stepId}@${stepVersion}] on topics [${topic}]` and waits for work.
Settings are in `src/main/resources/application.properties` (`eventconductor.worker.remote.*`): the engine,
the key, the topics, headers for a gateway, the delivery (polling, SSE or gRPC) and how many tasks at once.

${h} The engine side

A task reaches this worker when an ACTION step names its id and its topic:

```yaml
steps:
  - { id: start, type: START }
  - { id: ${stepId}, type: ACTION, topic: ${topic}, preconditionStepId: start }
  - { id: end, type: END, preconditionStepId: ${stepId} }
```

and the engine serves that topic to HTTP workers (`workflow.workers.http.enabled=true`,
`workflow.workers.http.topics=${topic}`, a key in `workflow.workers.http.api-keys.<name>`).

${h} Add a task

1. A `TaskHandler<In, Out>`, like `${handler}`: `In` is bound from the process variables by name, `Out` is merged
   back into the process. Throw `TaskFailure` to fail the step.
#if( $framework == 'java' )
2. Its `TaskRegistration` in `Tasks.all()`: the step id, a version and the topic.
#else
2. Its `TaskRegistration` bean in `Tasks`: the step id, a version and the topic.
#end
3. If it comes on another topic, add it to `eventconductor.worker.remote.topics`.
