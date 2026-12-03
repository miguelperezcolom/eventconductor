package io.mateu.workflow.infra.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * The price table the engine prices reported tokens with, when the reporter states no cost itself:
 *
 * <pre>
 * workflow:
 *   ai:
 *     pricing:
 *       currency: USD
 *       models:                       # per million tokens; the longest model-name prefix wins
 *         - model: claude-sonnet-5-5
 *           input: 3.00
 *           output: 15.00
 *           cached-input: 0.30        # optional; defaults to input
 * </pre>
 *
 * A list rather than a map, so a model name with dots ({@code gpt-4.1}) needs no escaping. A prefix covers a
 * model's dated snapshots ({@code claude-sonnet-5-5-20261001}). Empty by default: tokens are recorded, costs
 * only when a reporter (an AGENT runtime that knows its prices) states them.
 */
@ConfigurationProperties(prefix = "workflow.ai.pricing")
@Getter
@Setter
public class AiPricingProperties {

    /** The currency of the prices below. */
    private String currency = "USD";

    private List<ModelPrice> models = new ArrayList<>();

    @Getter
    @Setter
    public static class ModelPrice {
        /** A model name, or a prefix of one. */
        private String model;
        /** Price per million input tokens. */
        private BigDecimal input;
        /** Price per million output tokens. */
        private BigDecimal output;
        /** Price per million input tokens read from the prompt cache; defaults to {@link #input}. */
        private BigDecimal cachedInput;
    }
}
