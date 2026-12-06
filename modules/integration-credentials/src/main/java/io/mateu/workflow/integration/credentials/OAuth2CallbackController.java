package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Where the provider sends the browser back after consent: {@code GET /workflow/oauth2/callback?code=…&state=…}.
 * No API key — the single-use {@code state} is what authorises it (see {@link OAuth2Service#complete}); if your
 * application's security filter chain covers this path, the browser signs in first, and the flow must then have
 * been started by the same person. Answers a small page, or redirects to
 * {@code workflow.credentials.oauth2.completion-url}.
 */
@RestController
public class OAuth2CallbackController {

    private final OAuth2Service service;
    private final CredentialsProperties properties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public OAuth2CallbackController(OAuth2Service service, CredentialsProperties properties,
                                    ObjectProvider<CallerResolver> callerResolver) {
        this.service = service;
        this.properties = properties;
        this.callerResolver = callerResolver;
    }

    @GetMapping(OAuth2Service.CALLBACK_PATH)
    public ResponseEntity<String> callback(@RequestParam(value = "state", required = false) String state,
                                           @RequestParam(value = "code", required = false) String code,
                                           @RequestParam(value = "error", required = false) String error,
                                           @RequestParam(value = "error_description", required = false) String errorDescription) {
        var resolver = callerResolver.getIfAvailable();
        var caller = resolver == null ? null : resolver.current();
        var completion = service.complete(state, code, error, errorDescription, caller == null ? null : caller.subject());
        var completionUrl = properties.getOauth2().getCompletionUrl();
        if (completionUrl != null && !completionUrl.isBlank()) {
            var target = UriComponentsBuilder.fromUriString(completionUrl)
                    .queryParam("result", completion.authorized() ? "authorized" : "failed");
            if (completion.credential() != null) {
                target.queryParam("credential", completion.credential());
            }
            if (!completion.authorized()) {
                target.queryParam("error", completion.error());
            }
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, target.encode().build().toUriString())
                    .cacheControl(CacheControl.noStore()).build();
        }
        var title = completion.authorized() ? "Authorised" : "Not authorised";
        var page = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>" + title + "</title></head><body"
                + " style=\"font-family:sans-serif;margin:3em\"><h1>" + title + "</h1><p>"
                + HtmlUtils.htmlEscape(completion.message()) + "</p>"
                + (completion.authorized() ? "<p>You can close this window.</p>" : "") + "</body></html>";
        return ResponseEntity.status(completion.authorized() ? HttpStatus.OK : HttpStatus.BAD_REQUEST)
                .contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer").header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
                .body(page);
    }
}
