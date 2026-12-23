const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {
  dispatchTarget, findImplementations, findAllImplementations, actionSteps, stepFields, expressionVariables, definitionVariables,
  implementationFiles, handlerSource, registrationSource, contractHandlerSource, contractYaml, moduleRootOf, buildInfo, defaultPackage,
  defaultClassName, registrationClassName, callArguments, actionIdLines, parseRef, contractPackage,
} = require('../out/implementations');
const { parseDefinition } = require('../out/yamlEdit');
const { stepBlocks } = require('../out/nodeBreakpoints');

const plain = value => JSON.parse(JSON.stringify(value));

// Workers as people write them: a TaskHandler registered by hand, a method reference, a generated-contract
// implementation (Java and Kotlin), and the weaker string dispatch of a hand-written worker.
const SOURCES = [
  { path: '/ws/app/src/main/java/taller/hola/EnviarSaludo.java', text: `package taller.hola;

import io.mateu.workflow.worker.api.TaskHandler;

@Component
public class EnviarSaludo implements TaskHandler<EnviarSaludo.Entrada, EnviarSaludo.Salida> {
    public record Entrada(String nombre) {}
    public record Salida(String enviadoA) {}
    public Salida handle(Entrada e, TaskContext c) { return null; }
}
` },
  { path: '/ws/app/src/main/java/taller/hola/Registro.java', text: `package taller.hola;

@Component
public class Registro {
    public record Entrada(String nombre) {}

    Salida apuntar(Entrada entrada, TaskContext contexto) {
        return null;
    }
}
` },
  { path: '/ws/app/src/main/java/taller/hola/Tareas.java', text: `package taller.hola;

@Configuration
public class Tareas {
    @Bean
    TaskRegistration<EnviarSaludo.Entrada, EnviarSaludo.Salida> enviar(EnviarSaludo tarea) {
        return new TaskRegistration<>("enviar", 1, null, EnviarSaludo.Entrada.class, EnviarSaludo.Salida.class, tarea);
    }

    @Bean
    TaskRegistration<Registro.Entrada, Registro.Salida> apuntar(Registro registro) {
        return new TaskRegistration<>("apuntar", 1, null, Registro.Entrada.class,
                Registro.Salida.class, registro::apuntar);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Void> limpiar() {
        return new TaskRegistration<>("limpiar", 2, "otro", (Class) Map.class, Void.class, (in, ctx) -> null);
    }
}
` },
  { path: '/ws/app/src/main/java/com/acme/GreetHandler.java', text: `package com.acme;

import io.mateu.workflow.tasks.generated.greetings.GreetV1Task;

@Component
public class GreetHandler implements GreetV1Task {
}
` },
  { path: '/ws/app/src/main/kotlin/com/acme/GreetV2.kt', text: `package com.acme

@Component
class GreetTwo(private val repo: Repo) : GreetV2Task {
    override fun handle(input: GreetV2Input, context: TaskContext): GreetV2Output = TODO()
}
` },
  // Another project of the workspace: a remote worker dispatching on the step id.
  { path: '/ws/worker/src/main/java/taller/Tareas.java', text: `package taller;

public class Tareas {
    Map<String, Object> servir(String paso, Map<String, Object> v) {
        return switch (paso) {
            case "cobrar" -> cobrar(v);
            case "enviar" -> holaEnviar(v);
            case "a", "apuntar" -> Map.of();
            default -> throw new IllegalStateException(paso);
        };
    }
    void viejo(TaskExecutionRequested request) {
        if ("borrar-del-registro".equals(request.stepId())) { }
        switch (request.stepId()) {
            case "greet": break;
        }
    }
}
` },
  { path: '/ws/worker/src/main/kotlin/Worker.kt', text: `fun serve(step: String) = when (step) {
    "enviar" -> 1
    else -> if (step == "apuntar") 2 else 0
}
` },
];

test('the dispatch target: task reference first (pinned or not), else the step id', () => {
  assert.deepEqual(plain(dispatchTarget('charge', 'greet@2')), { id: 'greet', version: 2 });
  assert.deepEqual(plain(dispatchTarget('charge', 'greet')), { id: 'greet' });
  assert.deepEqual(plain(dispatchTarget('charge', '  ')), { id: 'charge' });
  assert.deepEqual(plain(dispatchTarget('charge')), { id: 'charge' });
});

test('a registered TaskHandler: the handler class, located by its declaration, named with the registration', () => {
  const found = plain(findImplementations(SOURCES, { id: 'enviar' }));
  assert.deepEqual(found[0], { label: 'EnviarSaludo', kind: 'TaskHandler · Tareas.java:7',
    ref: '/ws/app/src/main/java/taller/hola/EnviarSaludo.java:6' });
  // Then the weaker matches, in the remote worker (Java switch, Kotlin when).
  assert.deepEqual(found.slice(1).map(f => [f.label, f.kind, f.weak]), [
    ['Tareas.java:7', 'case "enviar"', true],
    ['Worker.kt:2', '"enviar" ->', true],
  ]);
});

test('a method reference resolves to the method; a lambda to the registration line', () => {
  const apuntar = plain(findImplementations(SOURCES, { id: 'apuntar' }));
  assert.deepEqual(apuntar[0], { label: 'Registro.apuntar', kind: 'TaskHandler · Tareas.java:12',
    ref: '/ws/app/src/main/java/taller/hola/Registro.java:7' });
  assert.ok(apuntar.some(f => f.kind === 'case "apuntar"'), 'a multi-label case');
  assert.ok(apuntar.some(f => f.kind === '== "apuntar"' && f.ref.endsWith('Worker.kt:3')));
  const limpiar = plain(findImplementations(SOURCES, { id: 'limpiar' }));
  assert.deepEqual(limpiar, [{ label: 'Tareas.java:18', kind: 'TaskRegistration (lambda)', ref: '/ws/app/src/main/java/taller/hola/Tareas.java:18' }]);
  assert.deepEqual(plain(findImplementations(SOURCES, { id: 'limpiar', version: 1 })), [], 'a pinned version is matched exactly');
});

test('a generated contract interface: every version for a bare id, the pinned one otherwise (Java and Kotlin)', () => {
  const all = plain(findImplementations(SOURCES, { id: 'greet' }));
  assert.deepEqual(all.filter(f => !f.weak).map(f => [f.label, f.kind]), [['GreetHandler', 'implements GreetV1Task'], ['GreetTwo', 'implements GreetV2Task']]);
  assert.deepEqual(all.filter(f => f.weak).map(f => f.kind), ['case "greet"']);
  const two = plain(findImplementations(SOURCES, { id: 'greet', version: 2 }));
  assert.deepEqual(two.filter(f => !f.weak).map(f => f.label), ['GreetTwo']);
});

test('equals comparisons are weak matches; nothing found is an empty list', () => {
  assert.deepEqual(plain(findImplementations(SOURCES, { id: 'borrar-del-registro' })).map(f => [f.kind, f.weak]),
    [['"borrar-del-registro".equals(…)', true]]);
  assert.deepEqual(plain(findImplementations(SOURCES, { id: 'nadie' })), []);
});

test('call arguments split at top-level commas only', () => {
  const text = 'new TaskRegistration<>("a", 1, null, Map.class, foo(1, 2), (x, y) -> bar(x, y))';
  assert.deepEqual(callArguments(text, text.indexOf('(')), ['"a"', '1', 'null', 'Map.class', 'foo(1, 2)', '(x, y) -> bar(x, y)']);
});

const HOLA = `id: hola
steps:
  - { id: start, type: START }
  - id: saludar
    type: TRANSFORM
    set:
      saludo: "Hola, \${nombre}."
  - id: cobrar
    type: ACTION
    task: charge@2
    input:
      amount: "\${booking.total}"
      currency: EUR
      retries: 3
      urgent: true
    output:
      chargeId: "id"
      chargedAt: "now"
      summary: "{'id': id, 'amount': result.amount}"
  - id: enviar
    type: ACTION
    preconditions: [ { stepId: saludar, expression: "aprobado == true" } ]
  - id: sub
    type: PROCESS
    steps:
      - { id: dentro, type: ACTION }
`;

test('ACTION steps (inline bodies included) and the id line each CodeLens goes on', () => {
  const definition = parseDefinition(HOLA);
  assert.deepEqual(actionSteps(definition).map(a => [a.id, a.task]), [['cobrar', 'charge@2'], ['enviar', undefined], ['dentro', undefined]]);
  assert.deepEqual(actionIdLines(stepBlocks(HOLA), definition).map(a => [a.id, a.idLine]), [['cobrar', 7], ['enviar', 19], ['dentro', 25]]);
});

test('fields from the step mappings: input names and constant types; output names read by the expressions', () => {
  const definition = parseDefinition(HOLA);
  const fields = plain(stepFields(definition, actionSteps(definition)[0].step));
  assert.deepEqual(fields.input, [{ name: 'amount', type: 'string' }, { name: 'currency', type: 'string' },
    { name: 'retries', type: 'integer' }, { name: 'urgent', type: 'boolean' }]);
  assert.deepEqual(fields.output.map(f => f.name), ['id', 'amount']);
  assert.equal(fields.inputFrom, 'mapping');
  assert.equal(fields.outputFrom, 'mapping');
});

test('without mappings: the definition\'s variables for the input (a guess), nothing for the output', () => {
  const definition = parseDefinition(HOLA);
  const fields = plain(stepFields(definition, actionSteps(definition)[1].step));
  assert.deepEqual(fields.input.map(f => f.name), ['saludo', 'nombre', 'booking', 'chargeId', 'chargedAt', 'summary', 'aprobado']);
  assert.equal(fields.inputFrom, 'definition');
  assert.deepEqual(fields.output, []);
  assert.equal(fields.outputFrom, 'none');
  assert.deepEqual(plain(expressionVariables("json:parse(raw).x > limit && process.id != '' && result.total")), ['raw', 'limit', 'total']);
  assert.deepEqual(plain(definitionVariables({ steps: [] })), []);
});

const FIELDS = { input: [{ name: 'nombre', type: 'string' }, { name: 'veces', type: 'integer' }], output: [{ name: 'enviadoA', type: 'string' }],
  inputFrom: 'mapping', outputFrom: 'mapping' };
const OPTIONS = { kind: 'handler', packageName: 'taller.hola', className: 'EnviarHandler', taskId: 'enviar', version: 1, stepId: 'enviar',
  workflowId: 'hola', stepName: 'Enviar el saludo', fields: FIELDS };

test('handler + registration: worker-api only, the registration in a class of its own', () => {
  const handler = handlerSource(OPTIONS);
  assert.match(handler, /^package taller\.hola;/);
  assert.match(handler, /public class EnviarHandler implements TaskHandler<EnviarHandler\.Input, EnviarHandler\.Output>/);
  assert.match(handler, /public record Input\(String nombre, Long veces\) \{\}/);
  assert.match(handler, /public record Output\(String enviadoA\) \{\}/);
  const imports = [...handler.matchAll(/^import ([\w.]+);/gm)].map(m => m[1]);
  assert.deepEqual(imports, ['io.mateu.workflow.worker.api.TaskContext', 'io.mateu.workflow.worker.api.TaskHandler', 'org.springframework.stereotype.Component']);
  assert.doesNotMatch(handler, /TaskRegistration|UpdateStepExecution|EmbeddedTaskExecutor/);
  const registration = registrationSource(OPTIONS);
  assert.match(registration, /public class EnviarRegistration/);
  assert.match(registration, /new TaskRegistration<>\("enviar", 1, null, EnviarHandler\.Input\.class, EnviarHandler\.Output\.class, handler\)/);
  assert.doesNotMatch(registration, /io\.mateu\.workflow\.(?!worker\.api)/, 'nothing but worker-api from EventConductor');
  assert.deepEqual(plain(implementationFiles(OPTIONS)).map(f => f.path),
    ['src/main/java/taller/hola/EnviarHandler.java', 'src/main/java/taller/hola/EnviarRegistration.java']);
  assert.equal(defaultClassName('borrar-del-registro'), 'BorrarDelRegistroHandler');
  assert.equal(registrationClassName('EnviarHandler'), 'EnviarRegistration');
  // An empty output with a TODO, when nothing says what the step returns.
  assert.match(handlerSource({ ...OPTIONS, fields: { ...FIELDS, output: [], outputFrom: 'none' } }), /TODO: the variables this step returns[\s\S]*public record Output\(\) \{\}/);
});

test('task contract: the .task.yaml from the step fields, and a handler implementing the generated interface', () => {
  const options = { ...OPTIONS, kind: 'contract', group: 'saludos', basePackage: 'com.acme.tasks' };
  const files = plain(implementationFiles(options));
  assert.deepEqual(files.map(f => f.path), ['src/main/resources/tasks/enviar.task.yaml', 'src/main/java/taller/hola/EnviarHandler.java']);
  const contract = parseDefinition(contractYaml(options));
  assert.deepEqual(plain(contract), { id: 'enviar', version: 1, group: 'saludos', description: 'Enviar el saludo',
    input: { nombre: { type: 'string' }, veces: { type: 'integer' } }, output: { enviadoA: { type: 'string' } } });
  const handler = contractHandlerSource(options);
  assert.match(handler, /import com\.acme\.tasks\.saludos\.EnviarV1Task;/);
  assert.match(handler, /public class EnviarHandler implements EnviarV1Task \{/);
  assert.match(handler, /public EnviarV1Output handle\(EnviarV1Input input, TaskContext context\)/);
  assert.doesNotMatch(handler, /TaskRegistration/, 'the generated auto-configuration registers it');
  const empty = contractHandlerSource({ ...options, fields: { input: [], output: [], inputFrom: 'none', outputFrom: 'none' } });
  assert.match(empty, /public Void handle\(Void input, TaskContext context\)/);
  assert.equal(contractPackage(undefined, 'Booking Ops'), 'io.mateu.workflow.tasks.generated.booking.ops');
});

test('where it goes: the nearest module upward, the pom\'s generator settings, the package of existing handlers', () => {
  const present = new Set(['/ws/app/pom.xml', '/ws/pom.xml']);
  assert.equal(moduleRootOf('/ws/app/src/main/resources/workflows', p => present.has(p)), '/ws/app');
  assert.equal(moduleRootOf('/elsewhere/x', p => present.has(p)), undefined);
  assert.equal(moduleRootOf('/g/svc/src', p => p === '/g/svc/build.gradle.kts'), '/g/svc');
  assert.deepEqual(plain(buildInfo('<parent><artifactId>task-module-parent</artifactId></parent><properties><ec.group>saludos</ec.group><ec.basePackage>com.acme</ec.basePackage></properties>')),
    { basePackage: 'com.acme', group: 'saludos', wired: true });
  assert.deepEqual(plain(buildInfo('<project/>')), { wired: false });
  assert.equal(defaultPackage(SOURCES.slice(0, 3)), 'taller.hola');
  assert.equal(defaultPackage([{ path: 'A.java', text: 'package com.x.app;\n@SpringBootApplication class A {}' },
    { path: 'B.java', text: 'package com.x;\nclass B {}' }]), 'com.x.app');
  assert.equal(defaultPackage([]), 'com.example');
  assert.deepEqual(plain(parseRef('/a/b:c/D.java:12')), { path: '/a/b:c/D.java', line: 12 });
});

// The workshop's real code, when it is on this machine (read only): EC_WORKSHOP_DEMO_DIR points at it.
const DEMO = process.env.EC_WORKSHOP_DEMO_DIR || path.join(process.env.HOME || '', 'IdeaProjects/workshop-local-run');
test('the workshop demo: hola-embebido\'s steps and the workshop worker', { skip: !fs.existsSync(path.join(DEMO, 'demo/hola-embebido')) }, () => {
  const files = [];
  const walk = dir => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (['target', 'build', 'node_modules', '.git', 'out'].includes(entry.name)) continue;
      const p = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(p); else if (/\.(java|kt)$/.test(entry.name)) files.push({ path: p, text: fs.readFileSync(p, 'utf8') });
    }
  };
  walk(path.join(DEMO, 'demo/hola-embebido'));
  walk(path.join(DEMO, 'worker'));
  const definition = parseDefinition(fs.readFileSync(path.join(DEMO, 'demo/hola-embebido/src/main/resources/workflows/hola.ec.yaml'), 'utf8'));
  const found = plain(findAllImplementations(files, actionSteps(definition)));
  const strong = id => found[id].filter(f => !f.weak).map(f => f.label);
  const weak = id => found[id].filter(f => f.weak).map(f => f.kind);
  assert.deepEqual(strong('enviar'), ['EnviarSaludo']);
  assert.deepEqual(strong('apuntar'), ['Registro.apuntar']);
  assert.deepEqual(strong('borrar-del-registro'), ['Registro.borrar']);
  assert.deepEqual(weak('enviar'), ['case "enviar"']);
  assert.deepEqual(weak('borrar-del-registro'), ['case "borrar-del-registro"']);
  assert.match(found.enviar[0].ref, /EnviarSaludo\.java:11$/);
});

// Registrations a @Bean method builds through a factory of the code's own — how the video-series app writes them.
const FACTORY = [
  { path: '/ws/series/DeepDiveHandlers.java', text: `package series;

@Configuration
public class DeepDiveHandlers {

    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Key> encodeKey() {
        return task("encode-key", Key.class, (input, context) -> {
            return new Key("KEY-" + input.get("room"));
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Sent> sendKey(Concierge concierge) {
        return task("send-key", Sent.class, concierge::send);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Charge> charge() throws Exception {
        return Registrations.versioned("charge", 2, new ChargeHandler());
    }

    void notARegistration() {
        log("encode-key", "only a log line");
    }
}
` },
  { path: '/ws/series/Concierge.java', text: `package series;

public class Concierge {
    Sent send(Map<String, Object> input, TaskContext context) { return null; }
}
` },
  { path: '/ws/series/ChargeHandler.java', text: `package series;
public class ChargeHandler implements TaskHandler<Map<String, Object>, Charge> {}
` },
  { path: '/ws/series/Workers.kt', text: `package series

@Bean
fun lateCheckout(): TaskRegistration<Map<String, Any>, Answer> = task("free-late-checkout", Answer::class.java) { input, _ ->
    Answer("free")
}
` },
];

test('a registration a @Bean builds through a factory: the call with the id, its lambda or its handler resolved', () => {
  assert.deepEqual(plain(findImplementations(FACTORY, { id: 'encode-key' })), [
    { label: 'DeepDiveHandlers.java:13', kind: 'TaskRegistration via task() (lambda)', ref: '/ws/series/DeepDiveHandlers.java:13' },
  ], 'the lambda: the registration line; a log call outside a TaskRegistration method is not one');
  assert.deepEqual(plain(findImplementations(FACTORY, { id: 'send-key' })), [
    { label: 'Concierge.send', kind: 'TaskHandler · DeepDiveHandlers.java:20', ref: '/ws/series/Concierge.java:4' },
  ]);
  assert.deepEqual(plain(findImplementations(FACTORY, { id: 'charge' })).map(f => [f.label, f.kind]),
    [['ChargeHandler', 'TaskHandler · DeepDiveHandlers.java:25']]);
  assert.deepEqual(plain(findImplementations(FACTORY, { id: 'charge', version: 1 })), [], 'a version the call states must match');
  assert.deepEqual(plain(findImplementations(FACTORY, { id: 'free-late-checkout' })).map(f => [f.label, f.kind]),
    [['Workers.kt:4', 'TaskRegistration via task()']], 'Kotlin: an expression-bodied fun declared as a TaskRegistration');
});
