package io.mateu.workflow.infra.in.ui;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.HttpRequestHandler;

import java.io.IOException;

/**
 * A console of the engine as far as {@code ConsoleAccessInterceptor} can tell: a handler of this package. No
 * stereotype annotation, so the application under test in this module does not pick it up.
 */
public class EmbeddedConsoleStandIn implements HttpRequestHandler {

    @Override
    public void handleRequest(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.getWriter().write("console");
    }
}
