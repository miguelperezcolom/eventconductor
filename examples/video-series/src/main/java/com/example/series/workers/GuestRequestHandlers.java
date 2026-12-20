package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/** Deep dive 18 (LLM_CALL and AGENT): the two ways {@code guest-request} ends, a note to people or a note on file. */
@Configuration
public class GuestRequestHandlers {

    public record Briefed(String briefing) {}

    public record Filed(String filedUnder) {}

    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    public TaskRegistration<Map<String, Object>, Briefed> briefFrontDesk() {
        return new TaskRegistration<Map<String, Object>, Briefed>("brief-front-desk", 1, "hotel", (Class) Map.class, Briefed.class,
                (input, context) -> new Briefed("On the front desk's list, for room " + input.get("room")));
    }

    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    public TaskRegistration<Map<String, Object>, Filed> fileRequest() {
        return new TaskRegistration<Map<String, Object>, Filed>("file-request", 1, "hotel", (Class) Map.class, Filed.class,
                (input, context) -> new Filed(String.valueOf(input.get("category"))));
    }
}
