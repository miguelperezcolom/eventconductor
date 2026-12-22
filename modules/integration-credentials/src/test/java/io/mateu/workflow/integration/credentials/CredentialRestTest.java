package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CredentialRestTest {

    MockMvc mvc;
    CredentialService service;
    CredentialsProperties credentialsProperties = new CredentialsProperties();

    @BeforeEach
    void setUp() {
        service = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)),
                name -> "used".equals(name) ? List.of("flow-a") : List.of(), HttpClient.newHttpClient(), Clock.systemUTC());
        var api = new MessageApiProperties();
        api.setApiKey("k");
        credentialsProperties.setServiceKey("svc");
        mvc = MockMvcBuilders.standaloneSetup(
                new CredentialRestController(service, api, new StaticListableBeanFactory().getBeanProvider(CallerResolver.class)),
                new CredentialAccessController(service, credentialsProperties)).build();
    }

    @Test
    void secretsGoInAndNeverComeBack() throws Exception {
        var created = mvc.perform(post("/workflow/api/credentials").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"gh\",\"type\":\"bearer\",\"hosts\":[\"api.github.com\"],\"secrets\":{\"token\":\"ghp_SECRET\"}}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        assertThat(created).contains("\"name\":\"gh\"").doesNotContain("ghp_SECRET");

        var listed = mvc.perform(get("/workflow/api/credentials").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(listed).contains("api.github.com").doesNotContain("ghp_SECRET");

        var one = mvc.perform(get("/workflow/api/credentials/gh").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(one).contains("usedBy").doesNotContain("ghp_SECRET");

        mvc.perform(put("/workflow/api/credentials/gh/secrets").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"secrets\":{\"token\":\"ghp_NEW\"}}"))
                .andExpect(status().isOk());
        var audit = mvc.perform(get("/workflow/api/credentials/gh/audit").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(audit).contains("rotated").doesNotContain("ghp_");
    }

    @Test
    void theApiKeyGuardsEverythingAndProblemsHaveTheirStatus() throws Exception {
        mvc.perform(get("/workflow/api/credentials")).andExpect(status().isUnauthorized());
        mvc.perform(get("/workflow/api/credentials/nope").header("X-Api-Key", "k")).andExpect(status().isNotFound());
        mvc.perform(post("/workflow/api/credentials").header("X-Api-Key", "k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\",\"type\":\"bearer\",\"hosts\":[],\"secrets\":{\"token\":\"t\"}}"))
                .andExpect(status().isBadRequest());
        service.create(new CredentialService.NewCredential("used", "bearer", null, List.of("a.com"), null,
                java.util.Map.of("token", "t")), "ana");
        mvc.perform(delete("/workflow/api/credentials/used").header("X-Api-Key", "k")).andExpect(status().isConflict());
    }

    @Test
    void theInternalEndpointNeedsTheServiceKey() throws Exception {
        service.create(new CredentialService.NewCredential("slack", "bearer", null, List.of("slack.com"), null,
                java.util.Map.of("token", "xoxb")), "ana");
        mvc.perform(post("/workflow/internal/credentials/slack/access")).andExpect(status().isUnauthorized());
        mvc.perform(post("/workflow/internal/credentials/slack/access").header("X-Service-Key", "wrong"))
                .andExpect(status().isUnauthorized());
        var body = mvc.perform(post("/workflow/internal/credentials/slack/access").header("X-Service-Key", "svc"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("\"token\":\"xoxb\"").contains("slack.com");
        mvc.perform(post("/workflow/internal/credentials/none/access").header("X-Service-Key", "svc"))
                .andExpect(status().isNotFound());
        service.disable("slack", null, "ana");
        mvc.perform(post("/workflow/internal/credentials/slack/access").header("X-Service-Key", "svc"))
                .andExpect(status().isConflict());

        credentialsProperties.setServiceKey(null);
        mvc.perform(post("/workflow/internal/credentials/slack/access").header("X-Service-Key", "svc"))
                .andExpect(status().isNotFound());
    }

    @Test
    void otherHostsAreRefusedWithoutTheSecretAndSayWhy() throws Exception {
        service.create(new CredentialService.NewCredential("gh", "bearer", null, List.of("api.github.com"), null,
                java.util.Map.of("token", "ghp_SECRET")), "ana");
        var patch = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/workflow/api/credentials/gh");
        var refused = mvc.perform(patch.header("X-Api-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hosts\":[\"evil.example\"]}"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(refused).contains("has to be entered again").contains("[token]").doesNotContain("ghp_SECRET");
        assertThat(service.access("gh").hosts()).containsExactly("api.github.com");

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/workflow/api/credentials/gh")
                        .header("X-Api-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"hosts\":[\"ghe.acme.com\"],\"secrets\":{\"token\":\"ghp_TYPED\"}}"))
                .andExpect(status().isOk());
        assertThat(service.access("gh").token()).isEqualTo("ghp_TYPED");
        assertThat(service.access("gh").hosts()).containsExactly("ghe.acme.com");
    }
}
