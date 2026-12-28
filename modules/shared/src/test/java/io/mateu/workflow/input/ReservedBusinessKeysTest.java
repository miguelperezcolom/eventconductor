package io.mateu.workflow.input;

import io.mateu.workflow.input.InputLimits.InputRejectedException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A PROCESS step finds its child by the key alone, so nobody else may start a process under one. */
class ReservedBusinessKeysTest {

    @Test
    void aCallerMayNotUseTheKeyOfAPROCESSStepsChild() {
        for (var key : new String[]{"parent:se-1", "parent:se-1#2", "parent:", "PARENT:se-1", "Parent:x"}) {
            assertThat(ReservedBusinessKeys.isReserved(key)).as(key).isTrue();
            assertThatThrownBy(() -> ReservedBusinessKeys.refuseReserved(key)).as(key)
                    .isInstanceOf(InputRejectedException.class).hasMessageContaining("parent:");
        }
    }

    @Test
    void aCallerMayNotUseAKeyTheFleetNotesAnEventUnder() {
        for (var key : new String[]{"ec:event-receipt:0a1b", "ec:event-receipt:", "EC:Event-Receipt:0a1b"}) {
            assertThatThrownBy(() -> ReservedBusinessKeys.refuseReserved(key)).as(key)
                    .isInstanceOf(InputRejectedException.class).hasMessageContaining("ec:event-receipt:");
        }
    }

    @Test
    void anyOtherKeyAndNoKeyPass() {
        for (var key : new String[]{null, "", "order-1", "parent", "my-parent:1", "parents:1", " parent:x", "ec:order-1", "ec:event-1"}) {
            assertThat(ReservedBusinessKeys.isReserved(key)).as(String.valueOf(key)).isFalse();
            assertThatCode(() -> ReservedBusinessKeys.refuseReserved(key)).doesNotThrowAnyException();
        }
    }

    /** The upstream channel also carries the engine's own child creations: the step's own key, and only that. */
    @Test
    void aCreationThatNamesItsParentStepMayCarryThatStepsKeyAndNoOther() {
        assertThatCode(() -> ReservedBusinessKeys.refuseReservedUnlessChildOf("parent:se-1", "se-1"))
                .doesNotThrowAnyException();
        assertThatCode(() -> ReservedBusinessKeys.refuseReservedUnlessChildOf("order-1", null))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> ReservedBusinessKeys.refuseReservedUnlessChildOf("parent:se-1", null))
                .isInstanceOf(InputRejectedException.class);
        assertThatThrownBy(() -> ReservedBusinessKeys.refuseReservedUnlessChildOf("parent:se-1", " "))
                .isInstanceOf(InputRejectedException.class);
        assertThatThrownBy(() -> ReservedBusinessKeys.refuseReservedUnlessChildOf("parent:se-2", "se-1"))
                .isInstanceOf(InputRejectedException.class);
    }
}
