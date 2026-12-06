package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OAuth2RestTest {

    FakeOAuth2Provider provider;
    CredentialsProperties properties = new CredentialsProperties();
    CredentialService credentials;
    OAuth2Service oauth2;
    MockMvc mvc;
    final AtomicReference<String> caller = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        provider = new FakeOAuth2Provider();
        credentials = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), Clock.systemUTC());
        oauth2 = new OAuth2Service(credentials, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), properties.getOauth2());
        var api = new MessageApiProperties();
        api.setApiKey("k");
        var beans = new StaticListableBeanFactory();
        beans.addBean("callerResolver", (CallerResolver) () -> caller.get() == null ? null
                : new AuthorizationContext(caller.get(), List.of(), List.of()));
        mvc = MockMvcBuilders.standaloneSetup(
                new OAuth2RestController(oauth2, api, beans.getBeanProvider(CallerResolver.class)),
                new OAuth2CallbackController(oauth2, properties, beans.getBeanProvider(CallerResolver.class)),
                new CredentialAccessController(credentials, properties)).build();
        properties.setServiceKey("svc");
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    private String createApp() throws Exception {
        return mvc.perform(post("/workflow/api/oauth2/apps").header("X-Api-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"google\",\"authorizationUri\":\"" + provider.authorizationUri()
                                + "\",\"tokenUri\":\"" + provider.tokenUri() + "\",\"scopes\":[\"sheets\"],"
                                + "\"hosts\":[\"sheets.googleapis.com\"],\"clientId\":\"" + FakeOAuth2Provider.CLIENT_ID
                                + "\",\"clientSecret\":\"" + FakeOAuth2Provider.CLIENT_SECRET + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
    }

    private String start(String name) throws Exception {
        var answer = mvc.perform(post("/workflow/api/oauth2/authorizations").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"credential\":\"" + name + "\",\"app\":\"google\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(answer).get("authorizationUrl").asText();
    }

    @Test
    void theConsentRoundTripOverHttp() throws Exception {
        var created = createApp();
        assertThat(created).contains("\"name\":\"google\"").doesNotContain(FakeOAuth2Provider.CLIENT_SECRET)
                .doesNotContain(FakeOAuth2Provider.CLIENT_ID);
        mvc.perform(get("/workflow/api/oauth2/apps")).andExpect(status().isUnauthorized());

        caller.set("ana");
        var url = start("sheets-acme");
        // The callback URL is derived from the request when redirect-uri is not configured.
        assertThat(FakeOAuth2Provider.query(java.net.URI.create(url).getRawQuery()).get("redirect_uri"))
                .isEqualTo("http://localhost/workflow/oauth2/callback");
        var back = provider.consent(url);

        var page = mvc.perform(get("/workflow/oauth2/callback").param("state", back.get("state")).param("code", back.get("code")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Credential &#39;sheets-acme&#39; is authorised").doesNotContain("at-").doesNotContain("rt-");
        assertThat(credentials.get("sheets-acme").createdBy()).isEqualTo("ana");

        var replay = mvc.perform(get("/workflow/oauth2/callback").param("state", back.get("state")).param("code", back.get("code")))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(replay).contains("already used");

        var view = mvc.perform(get("/workflow/api/oauth2/apps/google").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(view).contains("sheets-acme").doesNotContain(FakeOAuth2Provider.CLIENT_SECRET);

        var again = mvc.perform(post("/workflow/api/credentials/sheets-acme/reauthorize").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(again).contains("authorizationUrl");
        mvc.perform(delete("/workflow/api/oauth2/apps/google").header("X-Api-Key", "k")).andExpect(status().isConflict());
        mvc.perform(get("/workflow/api/oauth2/apps/google/audit").header("X-Api-Key", "k")).andExpect(status().isOk());
        mvc.perform(get("/workflow/api/oauth2/apps/nope").header("X-Api-Key", "k")).andExpect(status().isNotFound());
    }

    @Test
    void aStandaloneWorkerGetsOnlyTheAccessTokenAndARevokedGrantAs409NeedsReauth() throws Exception {
        createApp();
        var back = provider.consent(start("sheets-acme"));
        mvc.perform(get("/workflow/oauth2/callback").param("state", back.get("state")).param("code", back.get("code")))
                .andExpect(status().isOk());
        var access = mvc.perform(post("/workflow/internal/credentials/sheets-acme/access").header("X-Service-Key", "svc"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(access).contains("\"type\":\"bearer\"").contains("\"token\":\"at-").contains("expiresAt")
                .doesNotContain("rt-").doesNotContain(FakeOAuth2Provider.CLIENT_SECRET);

        credentials.needsReauth("sheets-acme", "refresh refused");
        var refused = mvc.perform(post("/workflow/internal/credentials/sheets-acme/access").header("X-Service-Key", "svc"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(refused).contains("NEEDS_REAUTH").contains("reauthorize");
    }

    @Test
    void aCallbackRequestAuthenticatedAsSomeoneElseIsRefused() throws Exception {
        createApp();
        caller.set("ana");
        var back = provider.consent(start("sheets-acme"));
        caller.set("mallory");
        var page = mvc.perform(get("/workflow/oauth2/callback").param("state", back.get("state")).param("code", back.get("code")))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("started by someone else");
        assertThat(credentials.list()).isEmpty();
    }

    @Test
    void theProvidersErrorIsEscapedAndTheCompletionUrlIsUsedWhenSet() throws Exception {
        createApp();
        var back = provider.consent(start("a"));
        var page = mvc.perform(get("/workflow/oauth2/callback").param("state", back.get("state"))
                        .param("error", "<script>alert(1)</script>"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain("<script>");

        properties.getOauth2().setCompletionUrl("https://console.acme.com/credentials");
        var next = provider.consent(start("b"));
        mvc.perform(get("/workflow/oauth2/callback").param("state", next.get("state")).param("code", next.get("code")))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://console.acme.com/credentials?result=authorized&credential=b"));
    }
}
