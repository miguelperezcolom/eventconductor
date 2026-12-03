package io.mateu.workflow.infra.in.ui.pages.process.childcruds;

import io.mateu.uidl.annotations.HiddenInList;
import io.mateu.uidl.interfaces.Identifiable;

import java.time.LocalDateTime;

/**
 * One line of a process's AI usage tab: a step attempt's spending on one model — or, first, the process total
 * ({@code step} "Total"). Cost reads as {@code 0.0123 USD}; empty when the usage could not be priced.
 */
public record AiUsageEntry(@HiddenInList String processId, @HiddenInList String id, LocalDateTime time, String step,
                           String type, Integer attempt, String outcome, String model, Long inputTokens,
                           Long outputTokens, Long totalTokens, String cost) implements Identifiable {
}
