package io.mateu.workflow.infra.in.ui.pages.process;

import io.mateu.uidl.data.Status;
import io.mateu.uidl.data.StatusType;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ProcessesTest {

    private final CommandDispatcher commandDispatcher = mock(CommandDispatcher.class);

    private Processes page() {
        return new Processes(null, commandDispatcher, null, null, null, null, null);
    }

    private ProcessRow row(String id) {
        return new ProcessRow(id, "P", null, new Status(StatusType.INFO, "Running"), null, null, null);
    }

    /**
     * The point of the bulk button: one click stops every ticked process, each addressed by its own
     * id so the request routes to the pod that owns it.
     */
    @Test
    void cancelRequestsCancellationForEverySelectedProcess() {
        page().cancel(List.of(row("p-1"), row("p-2"), row("p-3")));

        var captor = ArgumentCaptor.forClass(ProcessCancellationRequested.class);
        verify(commandDispatcher, times(3)).dispatch(captor.capture());
        assertThat(captor.getAllValues())
                .extracting(ProcessCancellationRequested::processId)
                .containsExactly("p-1", "p-2", "p-3");
        // Addressed by id, never by business key — a process without one would route nowhere.
        assertThat(captor.getAllValues())
                .extracting(ProcessCancellationRequested::businessKey)
                .containsOnlyNulls();
    }

    /** The id is what the event is keyed on, so the owning pod is the one that handles it. */
    @Test
    void cancelKeysEachRequestOnTheProcessId() {
        page().cancel(List.of(row("p-9")));

        var captor = ArgumentCaptor.forClass(ProcessCancellationRequested.class);
        verify(commandDispatcher).dispatch(captor.capture());
        assertThat(captor.getValue().partitionKey()).isEqualTo("p-9");
    }

    /** Nothing ticked, nothing dispatched — the button needs a selection anyway. */
    @Test
    void cancelWithNoSelectionDispatchesNothing() {
        page().cancel(List.of());

        verifyNoInteractions(commandDispatcher);
    }

    /** "Cancel all matching" turns the filter on screen — attributes included — into a batch operation. */
    @Test
    void theAllMatchingButtonsCreateABatchFromTheFilterOnScreen() {
        var batches = mock(io.mateu.workflow.application.services.BatchOperationService.class);
        var adapter = new io.mateu.workflow.infra.in.ui.adapters.SimpleProcessCrudAdapter(null, null, null, null, null, null, null);
        io.mateu.workflow.security.CallerResolver caller = () -> new io.mateu.workflow.security.AuthorizationContext("ana", List.of(), List.of());
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("batches", batches);
        var page = new Processes(adapter, commandDispatcher, null, null, caller,
                beans.getBeanProvider(io.mateu.workflow.application.services.BatchOperationService.class), null);
        var state = new java.util.HashMap<String, Object>();
        state.put("workflowDefinitionId", "orders");
        state.put("status", "ERROR,CANCELLED");
        state.put("attributes", "customerId = C-9");
        state.put("onlyErrors", true);
        state.put("createdFrom", "2026-10-01");
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        org.mockito.Mockito.when(request.runActionRq()).thenReturn(io.mateu.dtos.RunActionRqDto.builder()
                .componentState(state).build());
        var created = io.mateu.workflow.domain.batch.BatchOperation.create("b1",
                io.mateu.workflow.domain.batch.BatchOperationType.CANCEL,
                new io.mateu.workflow.domain.batch.BatchOperationFilter("orders", null, null, null, null, null, null, false, null),
                null, 4, null, java.time.LocalDateTime.now());
        org.mockito.Mockito.when(batches.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(created);

        assertThat(page.cancelAllMatching(request).text()).contains("b1", "CANCEL", "4 process(es)");
        var filter = ArgumentCaptor.forClass(io.mateu.workflow.domain.batch.BatchOperationFilter.class);
        verify(batches).create(org.mockito.ArgumentMatchers.eq(io.mateu.workflow.domain.batch.BatchOperationType.CANCEL),
                filter.capture(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any());
        assertThat(filter.getValue().workflowDefinitionId()).isEqualTo("orders");
        assertThat(filter.getValue().status()).containsExactlyInAnyOrder(
                io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR, io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED);
        assertThat(filter.getValue().query()).isEqualTo("customerId = C-9");
        assertThat(filter.getValue().onlyErrors()).isTrue();
        assertThat(filter.getValue().createdFrom()).isEqualTo(java.time.LocalDate.of(2026, 10, 1).atStartOfDay());

        org.mockito.Mockito.when(batches.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalArgumentException("A batch operation needs a filter"));
        assertThat(page.retryAllMatching(request).text()).contains("needs a filter");
    }

    private Processes withProcesses(io.mateu.workflow.application.out.ProcessRepository repository) {
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("processes", repository);
        return new Processes(null, commandDispatcher, null, null, null, null,
                beans.getBeanProvider(io.mateu.workflow.application.out.ProcessRepository.class));
    }

    /** A creation the engine dropped because the key is taken says so, instead of landing on «not found». */
    @Test
    void aBusinessKeyAnotherProcessHoldsIsReportedAndNotNavigatedTo() {
        var repository = mock(io.mateu.workflow.application.out.ProcessRepository.class);
        var holder = mock(io.mateu.workflow.domain.aggregates.Process.class);
        org.mockito.Mockito.when(holder.getId()).thenReturn("p-old");
        org.mockito.Mockito.when(holder.getStatus()).thenReturn(io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED);
        org.mockito.Mockito.when(repository.findById("p-new")).thenReturn(java.util.Optional.empty());
        org.mockito.Mockito.when(repository.findByBusinessKey("ewfew")).thenReturn(java.util.Optional.of(holder));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> withProcesses(repository).requireCreated("p-new", "ewfew"))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class)
                .hasMessageContaining("business key 'ewfew'")
                .hasMessageContaining("p-old")
                .hasMessageContaining("CANCELLED");
    }

    @Test
    void aCreatedProcessIsNavigatedTo() {
        var repository = mock(io.mateu.workflow.application.out.ProcessRepository.class);
        org.mockito.Mockito.when(repository.findById("p-new"))
                .thenReturn(java.util.Optional.of(mock(io.mateu.workflow.domain.aggregates.Process.class)));

        withProcesses(repository).requireCreated("p-new", "ewfew");
    }

    @Test
    void aProcessNotCreatedForAnotherReasonIsReportedToo() {
        var repository = mock(io.mateu.workflow.application.out.ProcessRepository.class);
        org.mockito.Mockito.when(repository.findById("p-new")).thenReturn(java.util.Optional.empty());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> withProcesses(repository).requireCreated("p-new", null))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class)
                .hasMessageContaining("did not create");
    }

    /**
     * A definition the caller may not start (its requiredRoles, another namespace) is refused by the use case. The
     * console says so — "Not allowed", naming the grant — instead of "Something went wrong" with a reference id.
     */
    @Test
    void startingAProcessTheCallerMayNotStartIsShownAsNotAllowed() {
        var useCase = mock(io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase.class);
        var refusal = io.mateu.workflow.security.FlowAuthorizationDeniedException.of("start workflow 'payroll'", "hana",
                List.of("payroll-admin"), List.of());
        org.mockito.Mockito.doThrow(refusal).when(useCase).handle(org.mockito.ArgumentMatchers.any());
        io.mateu.workflow.security.CallerResolver caller = () -> new io.mateu.workflow.security.AuthorizationContext("hana", List.of(), List.of());
        var page = new Processes(null, commandDispatcher, null, useCase, caller, null, null);
        var form = new CreateProcessForm();
        form.workflowDefinitionId = "payroll";
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        org.mockito.Mockito.when(request.getComponentState(CreateProcessForm.class)).thenReturn(form);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> page.create(request))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class)
                .hasMessageContaining("payroll-admin")
                .satisfies(e -> assertThat(((io.mateu.uidl.UserFacingException) e).title()).isEqualTo("Not allowed"));
    }

    /**
     * New in a namespace the caller is not granted: refused before anything is created, as the REST door refuses
     * it — before, the console created the process and then could not show it.
     */
    @Test
    void startingAProcessInANamespaceTheCallerIsNotGrantedCreatesNothing() {
        var useCase = mock(io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase.class);
        io.mateu.workflow.security.CallerResolver caller = () -> new io.mateu.workflow.security.AuthorizationContext("carl", List.of(), List.of("namespace:other"));
        var page = new Processes(null, commandDispatcher, null, useCase, caller, null, null);
        var namespaces = mock(io.mateu.workflow.application.services.NamespaceAccess.class);
        org.mockito.Mockito.doThrow(io.mateu.workflow.security.FlowAuthorizationDeniedException.of("start workflow 'payroll'", "carl",
                        List.of(), List.of("namespace:payroll")))
                .when(namespaces).refuseIfHidden(org.mockito.ArgumentMatchers.eq("payroll"), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("namespaces", namespaces);
        page.namespaceAccess = beans.getBeanProvider(io.mateu.workflow.application.services.NamespaceAccess.class);
        var form = new CreateProcessForm();
        form.workflowDefinitionId = "payroll";
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        org.mockito.Mockito.when(request.getComponentState(CreateProcessForm.class)).thenReturn(form);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> page.create(request))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class)
                .hasMessageContaining("namespace:payroll");
        org.mockito.Mockito.verifyNoInteractions(useCase);
    }

    /** "Retry/Cancel all matching" refused for the caller: an error message, like a filter the service rejects. */
    @Test
    void aBatchTheCallerMayNotCreateIsAnErrorMessage() {
        var batches = mock(io.mateu.workflow.application.services.BatchOperationService.class);
        var adapter = new io.mateu.workflow.infra.in.ui.adapters.SimpleProcessCrudAdapter(null, null, null, null, null, null, null);
        io.mateu.workflow.security.CallerResolver caller = () -> new io.mateu.workflow.security.AuthorizationContext("hana", List.of(), List.of());
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("batches", batches);
        var page = new Processes(adapter, commandDispatcher, null, null, caller,
                beans.getBeanProvider(io.mateu.workflow.application.services.BatchOperationService.class), null);
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        org.mockito.Mockito.when(request.runActionRq()).thenReturn(io.mateu.dtos.RunActionRqDto.builder()
                .componentState(new java.util.HashMap<>(java.util.Map.of("workflowDefinitionId", "orders"))).build());
        org.mockito.Mockito.when(batches.create(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(io.mateu.workflow.security.FlowAuthorizationDeniedException.of("create a batch operation", "hana",
                        List.of("workflow-admin"), List.of()));

        var message = page.cancelAllMatching(request);
        assertThat(message.variant()).isEqualTo(io.mateu.uidl.data.NotificationVariant.error);
        assertThat(message.text()).contains("workflow-admin");
    }

    /** The key is on another shard: the start goes there, nothing is created here, and the operator is told so. */
    @Test
    void aStartWhoseKeyIsOnAnotherShardIsSentThereAndSaidSo() {
        var useCase = mock(io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase.class);
        io.mateu.workflow.security.CallerResolver caller = () -> new io.mateu.workflow.security.AuthorizationContext("hana", List.of(), List.of());
        var page = new Processes(null, commandDispatcher, null, useCase, caller, null, null);
        var operations = mock(io.mateu.workflow.application.services.ProcessOperationsService.class);
        org.mockito.Mockito.when(operations.sendElsewhere(org.mockito.ArgumentMatchers.eq("orders"),
                        org.mockito.ArgumentMatchers.eq("order-1"), org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new io.mateu.workflow.application.services.ProcessOperationsService.Elsewhere("s1", "order-1", "p-9", "RUNNING"));
        page.operations = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("operations", operations))
                .getBeanProvider(io.mateu.workflow.application.services.ProcessOperationsService.class);
        var form = new CreateProcessForm();
        form.workflowDefinitionId = "orders";
        form.businessKey = "order-1";
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        org.mockito.Mockito.when(request.getComponentState(CreateProcessForm.class)).thenReturn(form);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> page.create(request))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class)
                .hasMessageContaining("shard 's1'").hasMessageContaining("p-9");
        org.mockito.Mockito.verifyNoInteractions(useCase);
    }
}
