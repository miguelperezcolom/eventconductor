package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.data.Status;
import io.mateu.uidl.data.StatusType;
import io.mateu.workflow.integration.credentials.CredentialStatus;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

final class CredentialFormats {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private CredentialFormats() {
    }

    static Status status(CredentialStatus status) {
        if (status == null) return null;
        return switch (status) {
            case ACTIVE -> new Status(StatusType.SUCCESS, "Active");
            case DISABLED -> new Status(StatusType.NONE, "Disabled");
            case NEEDS_REAUTH -> new Status(StatusType.DANGER, "Needs re-authorisation");
        };
    }

    static String when(Instant instant) {
        return instant == null ? "—" : WHEN.format(instant);
    }

    static String list(List<String> values) {
        return values == null || values.isEmpty() ? "—" : String.join(", ", values);
    }

    static String escape(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** The callback as this request reached the engine, for when workflow.credentials.oauth2.redirect-uri is not set. */
    static String callbackFromCurrentRequest(String callbackPath) {
        try {
            return org.springframework.web.servlet.support.ServletUriComponentsBuilder.fromCurrentContextPath()
                    .path(callbackPath).toUriString();
        } catch (RuntimeException noRequest) {
            return null;
        }
    }
}
