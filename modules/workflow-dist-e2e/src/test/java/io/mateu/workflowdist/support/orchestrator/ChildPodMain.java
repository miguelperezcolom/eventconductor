package io.mateu.workflowdist.support.orchestrator;

import io.mateu.workflow.time.EngineClock;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

import java.time.Clock;
import java.time.Duration;

/** A pod in a JVM of its own, so it can be killed with SIGKILL, or have another clock. */
public class ChildPodMain {

    public static void main(String[] args) {
        var offset = Long.getLong("childpod.clock-offset-ms", 0L);
        new SpringApplicationBuilder(DistOrchestratorApp.class).web(WebApplicationType.NONE).run(args);
        if (offset != 0) {
            // A node whose clock is wrong. Last: starting the engine puts the system's clock back.
            EngineClock.set(Clock.offset(Clock.systemDefaultZone(), Duration.ofMillis(offset)));
        }
        System.out.println("CHILD-POD-READY");
    }
}
