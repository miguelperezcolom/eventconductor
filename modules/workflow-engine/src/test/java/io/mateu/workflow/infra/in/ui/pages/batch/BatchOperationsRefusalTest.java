package io.mateu.workflow.infra.in.ui.pages.batch;

import io.mateu.uidl.UserFacingException;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.services.BatchOperationService;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Creating a batch operation from the console: a refusal is the operator's to read, not a bug — "Not allowed"
 * naming the grant, or what the service says about the filter — never "Something went wrong".
 */
class BatchOperationsRefusalTest {

    private final BatchOperationService batches = mock(BatchOperationService.class);
    private final BatchOperations page = new BatchOperations(batches, null, null);

    private HttpRequest request() {
        var form = new BatchOperationForm();
        form.type = io.mateu.workflow.domain.batch.BatchOperationType.CANCEL;
        var request = mock(HttpRequest.class);
        when(request.getComponentState(BatchOperationForm.class)).thenReturn(form);
        return request;
    }

    @Test
    void aCallerWhoMayNotCreateIsToldWhy() {
        when(batches.create(any(), any(), any(), any())).thenThrow(
                FlowAuthorizationDeniedException.of("create a batch operation", "hana", List.of(), List.of("workflow-admin")));
        assertThatThrownBy(() -> page.create(request()))
                .isInstanceOf(UserFacingException.class)
                .hasMessageContaining("workflow-admin")
                .satisfies(e -> assertThat(((UserFacingException) e).title()).isEqualTo("Not allowed"));
    }

    @Test
    void aFilterTheServiceRejectsIsShownAsWritten() {
        when(batches.create(any(), any(), any(), any())).thenThrow(new IllegalArgumentException("A batch operation needs a filter"));
        assertThatThrownBy(() -> page.create(request()))
                .isInstanceOf(UserFacingException.class)
                .hasMessage("A batch operation needs a filter")
                .satisfies(e -> assertThat(((UserFacingException) e).title()).isEqualTo("Batch operation not created"));
    }
}
