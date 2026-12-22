package io.mateu.workflow.infra.in.ui.pages.incidents;

import io.mateu.workflow.application.services.IncidentService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class IncidentDetailViewTest {

    /**
     * Opened after a Retry all, an incident has no failed process left. The page said so in one field
     * and left the members element null, and a null element fails the whole page to render: the
     * operator got "Something went wrong" instead of "resolved".
     */
    @Test
    void aResolvedIncidentRendersAPageSayingSoWithNoFieldLeftNull() {
        var service = mock(IncidentService.class);
        when(service.incident("gone")).thenReturn(null);

        var view = new IncidentDetailView(service).load("gone");

        assertThat(view.errorFamily).isEqualTo(IncidentDetailView.RESOLVED);
        assertThat(view.members).as("the element the page lays out").isNotNull();
        assertThat(view.members.content()).contains("resolved").contains("../incidents");
        assertThat(view.workflow).isNotNull();
        assertThat(view.step).isNotNull();
        assertThat(view.latestError).isNotNull();
        assertThat(view.firstSeen).isNotNull();
        assertThat(view.lastSeen).isNotNull();
        assertThat(view.toString()).as("the page title").isEqualTo("Incident (resolved)");
    }
}
