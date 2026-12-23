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

    MockHttpServletRequest crossSite(String method, String uri) {
        var request = new MockHttpServletRequest(method, uri);
        request.addHeader("Host", "engine:8080");
        request.addHeader("Sec-Fetch-Site", "cross-site");
        request.addHeader("Origin", "https://evil.example");
        return request;
    }

    int status(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        guard.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void mateusOwnEndpointsAreLeftToMateu() throws Exception {
        // Mateu accepts only JSON there (a cross-site page cannot send it without a preflight) and has its own CORS list
        assertThat(status(crossSite("POST", "/_workflow/mateu/v3/sync/home"))).isEqualTo(200);
        assertThat(status(crossSite("POST", "/mateu/mcp"))).isEqualTo(200);
    }

    @Test
    void theEnginesPathsCannotBorrowMateusExemption() throws Exception {
        assertThat(status(crossSite("POST", "/workflow/api/processes/p1/cancel;x=/mateu/v3/"))).isEqualTo(403);
        assertThat(status(crossSite("POST", "/workflow/api/processes/p1/mateu/v3/x"))).isEqualTo(403);
        assertThat(status(crossSite("POST", "//workflow/api/processes/p1/cancel"))).isEqualTo(403);
        assertThat(status(crossSite("POST", "/forms/api/tasks/t1/claim"))).isEqualTo(403);
    }

    @Test
    void openingAWorkerStreamIsJudgedLikeAPost() throws Exception {
        assertThat(status(crossSite("GET", "/workflow/api/workers/stream"))).isEqualTo(403);
        assertThat(status(crossSite("GET", "/workflow/api/processes"))).isEqualTo(200);
        var worker = new MockHttpServletRequest("GET", "/workflow/api/workers/stream");
        assertThat(status(worker)).isEqualTo(200);
    }

    @Test
    void theStandardForwardedHeaderNamesTheHostToo() throws Exception {
        var request = new MockHttpServletRequest("POST", "/workflow/api/processes/p1/cancel");
        request.addHeader("Host", "orchestrator:8080");
        request.addHeader("Forwarded", "for=1.2.3.4;proto=https;host=\"ec.example.com\", for=10.0.0.1");
        request.addHeader("Origin", "https://ec.example.com");
        assertThat(CrossSiteRequestGuard.forwardedHost(request)).isEqualTo("ec.example.com");
        assertThat(status(request)).isEqualTo(200);
    }

    @Test
    void headOnTheWorkerStreamIsJudgedLikeItsGet() throws Exception {
        // a no-cors fetch may use HEAD, and Spring serves HEAD with the GET handler
        assertThat(status(crossSite("HEAD", "/workflow/api/workers/stream"))).isEqualTo(403);
        assertThat(status(new MockHttpServletRequest("HEAD", "/workflow/api/workers/stream"))).isEqualTo(200);
    }

    static final String CHROME = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131 Safari/537.36";

    MockHttpServletRequest plainHttpGet(String userAgent, String... headers) {
        // plain HTTP, not localhost: browsers send no Sec-Fetch-*, and a GET carries no Origin
        var request = new MockHttpServletRequest("GET", "/workflow/api/workers/stream");
        request.addHeader("Host", "ec.internal:8105");
        if (userAgent != null) request.addHeader("User-Agent", userAgent);
        for (int i = 0; i < headers.length; i += 2) request.addHeader(headers[i], headers[i + 1]);
        return request;
    }

    @Test
    void overPlainHttpABrowsersRequestForTheWorkerStreamIsRefused() throws Exception {
        assertThat(status(plainHttpGet(CHROME, "Accept", "image/avif,*/*;q=0.8"))).isEqualTo(403); // <img>
        assertThat(status(plainHttpGet(CHROME, "Accept", "text/event-stream"))).isEqualTo(403); // no-cors fetch
        assertThat(status(plainHttpGet(CHROME, "Origin", "http://ec.internal:8105"))).isEqualTo(403); // not provable
        // provably same-origin, or a trusted origin
        assertThat(status(plainHttpGet(CHROME, "Sec-Fetch-Site", "same-origin"))).isEqualTo(200);
        assertThat(status(plainHttpGet(CHROME, "Origin", "https://ops.example.com"))).isEqualTo(200);
        // worker clients
        for (var ua : List.of("Java-http-client/21.0.5", "python-requests/2.32.3", "python-httpx/0.28.1", "curl/8.7.1",
                "node", "Go-http-client/1.1", "okhttp/4.12.0", "axios/1.7.9")) {
            assertThat(status(plainHttpGet(ua, "Accept", "text/event-stream"))).as(ua).isEqualTo(200);
        }
        assertThat(status(plainHttpGet(null))).isEqualTo(200);
    }

    @Test
    void overPlainHttpAPostIsJudgedByItsOrigin() {
        assertThat(guard.refuses("POST", null, "http://evil.example", "ec.internal:8105", null)).isTrue();
        assertThat(guard.refuses("POST", null, "http://ec.internal:8105", "ec.internal:8105", null)).isFalse();
    }

    @Test
    void hostNamesWithUnderscoresAreReadToo() {
        // Docker Compose service names; java.net.URI reads no host in them
        assertThat(guard.refuses("POST", null, "http://ec_engine:8080", "ec_engine:8080", null)).isFalse();
        assertThat(guard.refuses("POST", null, "http://other_app:8080", "ec_engine:8080", null)).isTrue();
        var trusting = new CrossSiteRequestGuard(List.of("http://ops_portal:3000"));
        assertThat(trusting.refuses("POST", "cross-site", "http://ops_portal:3000", "ec_engine:8080", null)).isFalse();
        assertThat(CrossSiteRequestGuard.normalizedOrigin("HTTP://EC_Engine:80")).isEqualTo("http://ec_engine");
        assertThat(CrossSiteRequestGuard.normalizedOrigin("https://[::1]:8443")).isEqualTo("https://[::1]:8443");
        assertThat(CrossSiteRequestGuard.normalizedOrigin("https://user@host")).isNull();
        assertThat(CrossSiteRequestGuard.normalizedOrigin("https://host/path")).isNull();
    }
}
