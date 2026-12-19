package io.mateu.workflow.infra.security;

import io.mateu.workflow.application.out.DeadLetterPublisher;
import io.mateu.workflow.security.signing.ProducerSigningAutoConfiguration;
import io.mateu.workflow.security.signing.SigningKeys;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.List;

/** Wires inbound authenticity and engine-verified tokens (design/security-context.md, phase 2). */
@Configuration
@EnableConfigurationProperties({SecurityContextProperties.Jwt.class, SecurityContextProperties.Inbound.class,
        SecurityContextProperties.InitiatorTokens.class, SecurityContextProperties.TokenExchange.class})
public class SecurityContextConfiguration {

    @Bean
    EngineBearerTokens engineBearerTokens(SecurityContextProperties.Jwt jwt,
                                          @Value("${workflow.security.claims.subject:preferred_username,sub}") List<String> subject,
                                          @Value("${workflow.security.claims.scopes:scope,scp}") List<String> scopes,
                                          @Value("${workflow.security.claims.roles:realm_access.roles,roles}") List<String> roles) {
        return new EngineBearerTokens(jwt, subject, scopes, roles);
    }

    @Bean
    InboundAuthenticity inboundAuthenticity(SecurityContextProperties.Inbound inbound, SigningKeys keys,
                                            ProducerSigningAutoConfiguration.SigningProperties signing,
                                            @Value("${spring.application.name:eventconductor}") String appName,
                                            EngineBearerTokens tokens,
                                            @Value("${workflow.security.context.claims:}") List<String> claims,
                                            ObjectProvider<DeadLetterPublisher> deadLetters) {
        var issuer = signing.issuerOr(appName);
        return new InboundAuthenticity(inbound, InboundAuthenticity.verifier(inbound, keys, issuer, tokens, claims),
                deadLetters);
    }

    @Bean
    TaskAssertions taskAssertions(SecurityContextProperties.InitiatorTokens initiatorTokens,
                                  @Value("${workflow.security.task-assertions.enabled:true}") boolean enabled,
                                  @Value("${workflow.security.task-assertions.ttl:24h}") java.time.Duration ttl,
                                  SigningKeys keys, ProducerSigningAutoConfiguration.SigningProperties signing,
                                  @Value("${spring.application.name:eventconductor}") String appName) {
        var assertions = new TaskAssertions(enabled, keys, signing.issuerOr(appName), ttl);
        return initiatorTokens.isEnabled()
                ? assertions.withInitiatorTokens(initiatorTokens.getAudience(), initiatorTokens.getTtl()) : assertions;
    }

    /**
     * The engine's token exchange ({@code workflow.security.token-exchange.*}): for workers that ask it
     * ({@code POST /workflow/api/workers/token-exchange}) and for those in its JVM. Only with a token-uri.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "workflow.security.token-exchange.token-uri")
    WorkerTokenExchange workerTokenExchange(SecurityContextProperties.TokenExchange exchange,
                                            SecurityContextProperties.InitiatorTokens initiatorTokens, SigningKeys keys,
                                            ProducerSigningAutoConfiguration.SigningProperties signing,
                                            @Value("${spring.application.name:eventconductor}") String appName,
                                            org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.StepExecutionRepository> stepExecutions) {
        return new WorkerTokenExchange(new io.mateu.workflow.security.signing.TokenExchanger(exchange.getTokenUri(),
                exchange.getClientId(), exchange.getClientSecret()), keys, signing.issuerOr(appName),
                initiatorTokens.getAudience(), java.time.Duration.ofMinutes(5), exchange.getAllowedAudiences())
                // Ended as this node's store has it. A step it does not hold (another shard's) is not judged here.
                .withFinishedTasks(taskId -> {
                    var repository = stepExecutions.getIfAvailable();
                    return repository != null && repository.findById(taskId)
                            .map(step -> step.getStatus() != null && step.getStatus().isTerminal()).orElse(false);
                });
    }

    @Bean
    io.mateu.workflow.application.out.EventIdentities eventIdentities(InboundAuthenticity inbound,
            @Value("${workflow.events.trusted-authcontext-sources:}") List<String> trustedSources) {
        return new VerifiedEventIdentities(inbound.verifier(), trustedSources);
    }

    @Bean
    EngineSigning engineSigning(ProducerSigningAutoConfiguration.ProducerSigningInstaller installer,
                                InboundAuthenticity inbound, SigningKeys keys,
                                ProducerSigningAutoConfiguration.SigningProperties signing,
                                @Value("${spring.application.name:eventconductor}") String appName) {
        if (inbound.active() && signing.getKeys().isEmpty()) {
            org.slf4j.LoggerFactory.getLogger(SecurityContextConfiguration.class).warn("Inbound authenticity is on but"
                    + " workflow.security.signing.keys is not set: this engine signs with a key generated at start, so"
                    + " another replica or shard refuses what it re-routes, and a restart invalidates messages in"
                    + " flight. Give every engine pod the same key (or register each one's JWKS as a producer).");
        }
        if (installer.signing() != null) return new EngineSigning(installer.signing());
        if (!inbound.active()) return new EngineSigning(null);
        var own = new io.mateu.workflow.security.signing.ProducerSigning(keys, signing.issuerOr(appName),
                signing.getAudience(), signing.getTtl(), true);
        // The replies a co-located worker or the forms engine send through WorkerReply are signed too.
        io.mateu.workflow.security.signing.ProducerSigning.install(own);
        return new EngineSigning(own);
    }

    /**
     * Where the engine verifies a bearer token itself: its REST API and every MCP endpoint — a Spring AI MCP
     * server's ({@code /mcp}, {@code /sse}) and Mateu's ({@code /mateu/mcp}), which drives the consoles.
     */
    static final List<String> VERIFIED_PATHS = List.of("/workflow/api", "/mcp", "/workflow/mcp", "/sse", "/mateu/mcp");

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    FilterRegistrationBean<BearerTokenVerificationFilter> bearerTokenVerificationFilter(EngineBearerTokens tokens) {
        var registration = new FilterRegistrationBean<>(new BearerTokenVerificationFilter(tokens, VERIFIED_PATHS));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.setEnabled(tokens.configured());
        return registration;
    }
}
