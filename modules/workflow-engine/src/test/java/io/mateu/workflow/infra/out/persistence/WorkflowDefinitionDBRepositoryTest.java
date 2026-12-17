package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.services.WorkflowDefinitionVersioningService;
import io.mateu.workflow.domain.aggregates.NodePosition;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The diagram arrangement's trip through JPA.
 *
 * <p>The validator here is the real one, not a mock, and that is the point of these tests as much
 * as the column is: {@code save} re-serialises the record and validates it against the schema, whose
 * root is {@code additionalProperties: false}. A component the schema does not declare does not fail
 * quietly here — it fails every save the engine ever makes.
 */
class WorkflowDefinitionDBRepositoryTest {

    private final WorkflowDefinitionEntityRepository entities =
            mock(WorkflowDefinitionEntityRepository.class);
    private final WorkflowDefinitionVersioningService versioning =
            mock(WorkflowDefinitionVersioningService.class);
    private final WorkflowDefinitionDBRepository repository =
            new WorkflowDefinitionDBRepository(entities, new WorkflowDefinitionValidator(), versioning);

    private WorkflowDefinition definition() {
        var step = new Step("start", "wf-1", StepType.START, "Start", null, null, null, null, false,
                null, null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
        return new WorkflowDefinition("wf-1", "Order", 1, null, false, 0, false, null, 0,
                List.of(step));
    }

    private WorkflowDefinitionEntity savedEntity(WorkflowDefinition definition) {
        when(versioning.reconcile(any())).thenReturn(1);
        repository.save(definition);
        var captor = ArgumentCaptor.forClass(WorkflowDefinitionEntity.class);
        verify(entities).save(captor.capture());
        return captor.getValue();
    }

    @Test
    void anArrangementSurvivesTheRoundTripThroughTheColumn() {
        var arranged = definition().withLayout(Map.of("start", new NodePosition(60, 160)));

        var entity = savedEntity(arranged);
        // What the column holds, not how it is spaced — the serializer pretty-prints.
        assertThat(entity.getLayoutJson()).contains("start").contains("60").contains("160");

        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));
        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                assertThat(loaded.layout()).containsExactly(
                        org.assertj.core.api.Assertions.entry("start", new NodePosition(60, 160))));
    }

    @Test
    void tagsSurviveTheRoundTripAndAbsentTagsLeaveTheColumnEmpty() {
        var tagged = definition().withTags(List.of("billing", "team:payments"));

        var entity = savedEntity(tagged);
        assertThat(entity.getTagsJson()).contains("billing").contains("team:payments");
        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));
        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                assertThat(loaded.tags()).containsExactly("billing", "team:payments"));
    }

    @Test
    void retentionSurvivesTheRoundTripInBothShapesAndAbsentLeavesTheColumnEmpty() {
        for (var retention : List.of(
                io.mateu.workflow.domain.aggregates.ProcessRetention.of("P30D"),
                io.mateu.workflow.domain.aggregates.ProcessRetention.perStatus(java.util.Map.of("error", "P180D", "completed", "forever")))) {
            org.mockito.Mockito.clearInvocations(entities);
            var entity = savedEntity(definition().withRetention(retention));
            when(entities.findById("wf-1")).thenReturn(Optional.of(entity));
            assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                    assertThat(loaded.retention()).isEqualTo(retention));
        }
        org.mockito.Mockito.clearInvocations(entities);
        assertThat(savedEntity(definition()).getRetentionJson()).isNull();
        org.mockito.Mockito.clearInvocations(entities);
        assertThat(savedEntity(definition().withRetention(
                io.mateu.workflow.domain.aggregates.ProcessRetention.of("P30D"))).getRetentionJson()).isEqualTo("\"P30D\"");
        // Unreadable: the engine defaults decide rather than the definition failing to load.
        assertThat(WorkflowDefinitionDBRepository.retentionFromJson("{not json")).isNull();
        assertThat(WorkflowDefinitionDBRepository.retentionFromJson(" ")).isNull();
    }

    @Test
    void absentTagsLeaveTheColumnEmpty() {
        assertThat(savedEntity(definition()).getTagsJson()).isNull();
    }

    /** A workflow nobody arranged leaves the column null, which is what old rows already read as. */
    @Test
    void anUnarrangedDefinitionLeavesTheColumnEmpty() {
        var entity = savedEntity(definition());

        assertThat(entity.getLayoutJson()).isNull();

        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));
        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                assertThat(loaded.layout()).isNull());
    }

    /**
     * A layout that cannot be read costs the layout, not the definition. Coordinates are
     * presentation: a row whose JSON is somehow unreadable should give you a graph that lays itself
     * out, not a workflow the engine refuses to load.
     */
    @Test
    void anUnreadableArrangementLoadsAsNoArrangement() {
        var entity = savedEntity(definition());
        entity.setLayoutJson("{ this is not json");

        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));

        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded -> {
            assertThat(loaded.layout()).isNull();
            assertThat(loaded.name()).isEqualTo("Order");
        });
    }

    // --- flow authorization: requiredScopes / requiredRoles (V67) -------------------------------------------

    @Test
    void requiredScopesAndRolesSurviveTheRoundTrip() {
        var restricted = definition().withRequirements(List.of("payroll:start"), List.of("payroll-admins"));

        var entity = savedEntity(restricted);
        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));

        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded -> {
            assertThat(loaded.requiredScopes()).containsExactly("payroll:start");
            assertThat(loaded.requiredRoles()).containsExactly("payroll-admins");
        });
    }

    @Test
    void anOpenDefinitionIsStoredAsEmptyListsNotAsUnknown() {
        var entity = savedEntity(definition());

        // Written as [] so a row stored since V67 is never mistaken for one from before it.
        assertThat(entity.getRequiredScopesJson()).isNotNull();
        assertThat(entity.getRequiredRolesJson()).isNotNull();
        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));
        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded -> {
            assertThat(loaded.requiredScopes()).isEmpty();
            assertThat(loaded.requiredRoles()).isEmpty();
        });
    }

    @Test
    void aRowStoredBeforeV67TakesItsRequirementsFromItsLatestVersion() {
        var entity = savedEntity(definition());
        entity.setRequiredScopesJson(null);
        entity.setRequiredRolesJson(null);
        var versions = mock(WorkflowDefinitionVersionEntityRepository.class);
        var version = new WorkflowDefinitionVersionEntity();
        version.setSnapshotJson(io.mateu.core.infra.JsonSerializer.toJson(
                definition().withRequirements(List.of(), List.of("payroll-admins"))));
        when(versions.findTopByDefinitionIdOrderByVersionDesc("wf-1")).thenReturn(Optional.of(version));
        repository.setVersionRepository(versions);
        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));

        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                assertThat(loaded.requiredRoles()).containsExactly("payroll-admins"));
    }

    /**
     * The guard against the next lost component: a definition with every optional component set comes back
     * from the row equal to what was saved. requiredScopes/requiredRoles were missing from the row from the
     * day flow authorization shipped, and nothing noticed, because no test compared the whole record.
     */
    @Test
    void everyComponentSurvivesTheRoundTrip() {
        var full = definition()
                .withRequirements(List.of("orders:start"), List.of("ops"))
                .withMaxSteps(50)
                .withLayout(Map.of("start", new NodePosition(10, 20)))
                .withTags(List.of("billing"))
                .withBusinessKeyPolicy("allowAfterFinished")
                .withNamespace("billing");

        var entity = savedEntity(full);
        when(entities.findById("wf-1")).thenReturn(Optional.of(entity));

        assertThat(repository.findById("wf-1")).hasValueSatisfying(loaded ->
                assertThat(loaded).usingRecursiveComparison().isEqualTo(full));
    }
}
