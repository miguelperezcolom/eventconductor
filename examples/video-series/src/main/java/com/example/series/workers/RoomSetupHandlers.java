package com.example.series.workers;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Season 2, deep dive 19 (DYNAMIC): the workers of {@code room-setup}. {@code plan-room} reads the extras the guest asked
 * for and answers with the steps that get the room ready; the others do one of those steps. Deterministic.
 *
 * <p>This app is the engine too, so the plan is handed over in process ({@link StepsInjected}); a Kafka worker calls
 * {@code WorkerReply.injectAndComplete}, an HTTP one {@code POST …/workers/tasks/{id}/inject}.
 */
@Configuration
public class RoomSetupHandlers {

    public record Plan(int planned) {}
    public record Done(String lastDone) {}
    public record Told(String reception) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Plan> planRoom(ObjectProvider<ProcessUpstreamEventUseCase> engine) {
        return task("plan-room", Plan.class, (input, context) -> {
            var steps = plan(extras(input.get("extras")));
            var json = JSON.writeValueAsString(steps);
            var injection = new StepsInjected(context.taskExecutionId(), context.processId(), json);
            engine.getObject().handle(new ProcessUpstreamEventCommand(injection));  // first the steps…
            return new Plan(steps.size());  // …then plan-room is done
        });
    }

    /** The steps that get the room ready: each extra waits for the plan, reception is told when all are done. */
    static List<Map<String, Object>> plan(List<String> extras) {
        var steps = new ArrayList<Map<String, Object>>();
        var last = new ArrayList<String>();
        for (var extra : extras) {
            steps.add(step(extra, "Bring: " + extra, "bring-extra", "plan-room"));
            if (extra.equals("cot")) {                      // a cot is checked before a baby sleeps in it
                steps.add(step("check-cot", "Check the cot", "check-extra", "cot"));
                last.add("check-cot");
            } else {
                last.add(extra);
            }
        }
        steps.add(Map.of("id", "all-set", "type", "JOIN", "name", "All set", "preconditionStepIds", last));
        steps.add(step("tell-reception", "Tell reception", "tell-reception", "all-set"));
        return steps;
    }

    private static Map<String, Object> step(String id, String name, String task, String after) {
        var step = new LinkedHashMap<String, Object>();
        step.put("id", id);
        step.put("type", "ACTION");
        step.put("name", name);
        step.put("task", task);
        step.put("topic", "hotel");
        step.put("preconditionStepId", after);
        return step;
    }

    /** A list variable reaches a Map input as its JSON text. */
    private static List<String> extras(Object value) throws Exception {
        return List.of(JSON.readValue(String.valueOf(value), String[].class));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Done> bringExtra() {
        return task("bring-extra", Done.class, (input, context) -> new Done(context.stepId()));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Done> checkExtra() {
        return task("check-extra", Done.class, (input, context) -> new Done(context.stepId()));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Told> tellReception() {
        return task("tell-reception", Told.class,
                (input, context) -> new Told("Room " + input.get("room") + " is ready for " + input.get("guest")));
    }
}
