package io.mateu.workflow.security.browser;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CrossSiteRequestGuardTest {

    final CrossSiteRequestGuard guard = new CrossSiteRequestGuard(List.of("https://ops.example.com"));

    @Test
    void aCrossSiteBrowserPostIsRefused() {
        assertThat(guard.refuses("POST", "cross-site", "https://evil.example", "engine:8080", null)).isTrue();
        assertThat(guard.refuses("POST", "same-site", "https://other.engine.example", "engine.example", null)).isTrue();
        // what a form, a fetch or a beacon of another site sends, whatever its content type
        assertThat(guard.refuses("PUT", "cross-site", null, "engine:8080", null)).isTrue();
        assertThat(guard.refuses("DELETE", "cross-site", "https://evil.example", "engine:8080", null)).isTrue();
    }

    @Test
    void theAppsOwnPagesPass() {
        assertThat(guard.refuses("POST", "same-origin", "http://engine:8080", "engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", "none", null, "engine:8080", null)).isFalse();
    }

    @Test
    void machineClientsPass() {
        // workers, IDE plugins, scripts, webhooks: no fetch metadata, no Origin
        assertThat(guard.refuses("POST", null, null, "engine:8080", null)).isFalse();
        assertThat(guard.refuses("DELETE", "", "", "engine:8080", null)).isFalse();
    }

    @Test
    void safeMethodsAlwaysPass() {
        for (var method : List.of("GET", "HEAD", "OPTIONS", "TRACE", "get")) {
            assertThat(guard.refuses(method, "cross-site", "https://evil.example", "engine:8080", null)).isFalse();
        }
    }

    @Test
    void withoutFetchMetadataTheOriginMustBeThisHost() {
        assertThat(guard.refuses("POST", null, "https://evil.example", "engine:8080", null)).isTrue();
        assertThat(guard.refuses("POST", null, "null", "engine:8080", null)).isTrue();
        assertThat(guard.refuses("POST", null, "file://", "engine:8080", null)).isTrue();
        assertThat(guard.refuses("POST", null, "http://engine:8080", "engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", null, "https://engine.example", "engine.example:443", null)).isFalse();
        // behind a proxy: the host the browser used is the forwarded one
        assertThat(guard.refuses("POST", null, "https://ec.example.com", "orchestrator:8080", "ec.example.com, lb"))
                .isFalse();
        assertThat(guard.refuses("POST", null, "https://evil.example", "orchestrator:8080", "ec.example.com"))
                .isTrue();
    }

    @Test
    void aTrustedOriginPasses() {
        assertThat(guard.refuses("POST", "cross-site", "https://ops.example.com", "engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", "cross-site", "https://OPS.example.com:443", "engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", null, "https://ops.example.com", "engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", "cross-site", "http://ops.example.com", "engine:8080", null)).isTrue();
    }

    @Test
    void aRefusalStopsTheChainWith403() throws Exception {
        var request = new MockHttpServletRequest("POST", "/workflow/api/processes/p1/cancel");
        request.addHeader("Host", "engine:8080");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        request.addHeader("Origin", "https://evil.example");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        guard.doFilter(request, response, chain);
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentAsString()).isEqualTo(CrossSiteRequestGuard.MESSAGE);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aPassingRequestReachesTheChain() throws Exception {
        var request = new MockHttpServletRequest("POST", "/workflow/api/processes/p1/cancel");
        request.addHeader("Host", "engine:8080");
        var chain = new MockFilterChain();
        guard.doFilter(request, new MockHttpServletResponse(), chain);
        assertThat(chain.getRequest()).isSameAs(request);
    }
}
