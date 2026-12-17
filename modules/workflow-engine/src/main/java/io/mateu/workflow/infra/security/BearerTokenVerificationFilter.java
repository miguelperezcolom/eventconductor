package io.mateu.workflow.infra.security;

import io.mateu.workflow.security.VerifiedBearerCallerResolver;
import io.mateu.workflow.security.signing.BearerTokenVerifier;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Verifies a request's bearer token when the engine is configured to ({@code workflow.security.jwt.*}): a token that
 * verifies makes its caller the request's identity ({@link VerifiedBearerCallerResolver}) and lets the request
 * through the engine API's door; one that does not is answered 401 with the reason — never read as an anonymous
 * caller, never passed on to be read unverified. A request with no bearer token is left to the other rules.
 */
@Slf4j
public class BearerTokenVerificationFilter extends OncePerRequestFilter {

    private static final String BEARER = "Bearer ";
    private final EngineBearerTokens tokens;
    private final List<String> paths;

    public BearerTokenVerificationFilter(EngineBearerTokens tokens, List<String> paths) {
        this.tokens = tokens;
        this.paths = paths;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        var path = request.getRequestURI().substring(request.getContextPath().length());
        return paths.stream().noneMatch(path::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            chain.doFilter(request, response);
            return;
        }
        try {
            var caller = tokens.verifier().verify(header.substring(BEARER.length()));
            request.setAttribute(VerifiedBearerCallerResolver.ATTRIBUTE, caller);
        } catch (BearerTokenVerifier.InvalidTokenException e) {
            refuse(response, "invalid_token", "The bearer token was refused: " + e.getMessage());
            return;
        } catch (RuntimeException e) {
            log.warn("Could not verify a bearer token: {}", e.getMessage());
            refuse(response, "temporarily_unavailable", "The bearer token could not be verified now");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void refuse(HttpServletResponse response, String error, String detail) throws IOException {
        response.setStatus(401);
        response.setHeader("WWW-Authenticate", "Bearer error=\"" + error + "\"");
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,\"detail\":\""
                + detail.replace("\\", "\\\\").replace("\"", "'") + "\"}");
    }
}
