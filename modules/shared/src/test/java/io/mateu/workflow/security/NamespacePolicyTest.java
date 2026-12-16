package io.mateu.workflow.security;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class NamespacePolicyTest {

    private static final NamespacePolicy ON = new NamespacePolicy(true);

    private static AuthorizationContext caller(String... roles) {
        return new AuthorizationContext("alice", List.of(), List.of(roles));
    }

    @Test
    void offEveryoneSeesEverything() {
        assertThat(NamespacePolicy.DISABLED.canSee(null, "hotel")).isTrue();
        assertThat(NamespacePolicy.DISABLED.visibleNamespaces(caller())).isEmpty();
    }

    @Test
    void onANamespaceNeedsItsGrant() {
        assertThat(ON.canSee(caller("namespace:hotel"), "hotel")).isTrue();
        assertThat(ON.canSee(caller("namespace:hotel"), "finance")).isFalse();
        assertThat(ON.canSee(caller(), "hotel")).isFalse();
        assertThat(ON.canSee(null, "hotel")).isFalse();
    }

    @Test
    void aScopeGrantsItToo() {
        var withScope = new AuthorizationContext("bob", List.of("namespace:finance"), List.of());
        assertThat(ON.canSee(withScope, "finance")).isTrue();
    }

    @Test
    void theWildcardAndTheSystemSeeAll() {
        assertThat(ON.canSee(caller("namespace:*"), "finance")).isTrue();
        assertThat(ON.visibleNamespaces(caller("namespace:*"))).isEmpty();
        assertThat(ON.canSee(AuthorizationContext.SYSTEM, "finance")).isTrue();
        // A look-alike "system" caller is an ordinary one.
        assertThat(ON.canSee(new AuthorizationContext("system", List.of(), List.of()), "finance")).isFalse();
    }

    @Test
    void whatHasNoNamespaceIsGlobal() {
        assertThat(ON.canSee(caller(), null)).isTrue();
        assertThat(ON.canSee(null, " ")).isTrue();
    }

    @Test
    void theVisibleNamespacesAreTheGrantedOnes() {
        assertThat(ON.visibleNamespaces(caller("namespace:hotel", "namespace:spa", "admin")))
                .isEqualTo(Optional.of(Set.of("hotel", "spa")));
        assertThat(ON.visibleNamespaces(null)).isEqualTo(Optional.of(Set.of()));
    }

    @Test
    void aFilterNarrowsWithinWhatIsVisible() {
        var c = caller("namespace:hotel", "namespace:spa");
        assertThat(ON.matches(c, "hotel", "hotel")).isTrue();
        assertThat(ON.matches(c, "spa", "hotel")).isFalse();
        assertThat(ON.matches(c, null, "-")).isTrue();
        assertThat(ON.matches(c, "hotel", "-")).isFalse();
        assertThat(ON.matches(c, "finance", "finance")).as("a filter never widens").isFalse();
        assertThat(NamespacePolicy.DISABLED.matches(null, "finance", "finance")).isTrue();
    }

    @Test
    void names() {
        assertThat(NamespacePolicy.isValidName("hotel-ops.eu_1")).isTrue();
        assertThat(NamespacePolicy.isValidName("Hotel")).isFalse();
        assertThat(NamespacePolicy.isValidName("-x")).isFalse();
        assertThat(NamespacePolicy.isValidName("*")).isFalse();
    }
}
