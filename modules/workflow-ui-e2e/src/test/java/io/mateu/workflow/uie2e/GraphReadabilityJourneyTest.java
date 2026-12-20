package io.mateu.workflow.uie2e;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.uie2e.support.AbstractUiE2eTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the diagram has to say without being asked: what ran when, and every condition on it.
 *
 * <p>Both of these are about a graph being read rather than a graph being correct. The nodes and
 * the lines can all be right and the picture still fail its reader — a number missing where the
 * order is the question, a condition drawn on top of the step it applies to.
 */
class GraphReadabilityJourneyTest extends AbstractUiE2eTest {

    private static final Duration THE_GRAPH_LAYS_OUT = Duration.ofSeconds(10);

    /**
     * The shape of a workflow does not say what order a run took. Two branches drawn side by side
     * ran in some order; a step drawn between two others may have run before both. The tick says a
     * step ran, and this says when.
     */
    @Test
    void theDiagramNumbersTheStepsInTheOrderTheyRan() {
        var id = startProcess("ui-greeting", "graph-order");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> detail.stepOrderNumbers().size() >= 3);

        // ui-greeting is start → greet → end, and a finished process ran them in that order.
        assertThat(detail.stepOrderNumbers())
                .as("every step that ran carries its place in the run")
                .containsEntry("start", "1")
                .containsEntry("greet", "2")
                .containsEntry("end", "3");
    }

    /**
     * A guard chip is drawn over the lines, which is right — it belongs to the way in, not to the
     * step. The trouble is that an expression is as long as its author needed it to be, and a chip
     * drawn in full can be wider than the nodes it sits between, hiding the very step it is a
     * condition for.
     */
    @Test
    void noGuardChipIsDrawnOnTopOfAStep() {
        var id = startProcess("ui-guards", "graph-guards");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> !detail.stepOrderNumbers().isEmpty());

        assertThat(detail.guardChipsCoveringNodes())
                .as("a condition must not cover the step it is a condition for")
                .isEmpty();
    }

    /**
     * A CHOICE writes its name under its diamond, and its guarded ways leave right there. A chip
     * placed on the first stretch of such a way covered the name of the decision it belongs to.
     */
    @Test
    void noGuardChipIsDrawnOnTopOfAStepsName() {
        var id = startProcess("ui-choice-guards", "graph-choice-guards",
                new Variable("tier", "silver"), new Variable("hours", "2"));

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> !detail.stepOrderNumbers().isEmpty());

        assertThat(detail.guardChipsCoveringNames())
                .as("a condition must not cover the name of the step its way leaves from")
                .isEmpty();
        assertThat(detail.guardChipsCoveringNodes())
                .as("nor the steps themselves")
                .isEmpty();
    }

    /**
     * A USER_TASK's last escalation can route the process on ({@code escalateTo}), exactly as an
     * {@code onTimeoutStepId} does — and is drawn the same way: an on-timeout line, not a second
     * flow with a "false" chip on it.
     */
    @Test
    void anEscalateToRouteIsDrawnAsTheTasksOnTimeoutEdge() {
        var id = startProcess("ui-escalation", "graph-escalation");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> !detail.drawnEdges().isEmpty());

        assertThat(detail.drawnEdges())
                .as("the escalation route is the task's on-timeout edge")
                .contains("timeout-edge:approve~t~gm-review")
                .doesNotContain("edge:approve->gm-review", "guard:approve->gm-review");
    }

    /**
     * A card shows up to 22 characters of a name, but characters are not widths: a 21- or 22-character
     * name in a wide face ran under the type glyph in the card's top-right corner. The title stops short
     * of the corner, ending in "…" when it has to; a name that fits is shown as it is.
     */
    @Test
    void noCardTitleRunsUnderTheCornerGlyph() {
        var id = startProcess("ui-long-names", "graph-long-names");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> detail.cardTitles().size() >= 3);

        assertThat(detail.titlesRunningIntoTheCorner())
                .as("a title must not run under the glyph or badges in its card's corner")
                .isEmpty();
        assertThat(detail.cardTitles())
                .as("a name that fits is shown whole")
                .containsEntry("greet", "Greet")
                .as("one that does not ends in an ellipsis")
                .hasEntrySatisfying("warm", title -> assertThat(title).endsWith("…"));
    }

    /**
     * And the shortening cannot be the end of it: a condition nobody can read in full is a
     * condition nobody can check. The whole expression is one hover away, and this asserts it is
     * really there — the same text, not the truncation drawn twice.
     */
    @Test
    void theWholeExpressionIsOneHoverAway() {
        var id = startProcess("ui-guards", "graph-guards-hover");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> detail.firstGuardFullText() != null);

        assertThat(detail.firstGuardFullText())
                .as("the expansion carries the expression as written, not the shortened form")
                .contains("customerTier")
                .doesNotContain("…");
    }

    /**
     * Loops and multi-instance are read off the picture: a forEach is a stack of cards saying what it
     * runs over, a repeat says what it waits for, a loopBack is a line going back with its condition
     * on it — and a process that ran them says how many iterations and runs it took.
     */
    @Test
    void loopsAndForEachAreDrawnAsWhatTheyAre() {
        var id = startProcess("ui-loops", "graph-loops");
        awaitUntil(Duration.ofSeconds(20), () -> processes.findById(id).orElseThrow().getStatus()
                == io.mateu.workflow.domain.aggregates.ProcessStatus.COMPLETED);

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> detail.loopShapes().stream().anyMatch(s -> s.startsWith("loop-edge:")));

        assertThat(detail.loopShapes())
                .contains("stack:each", "loop-edge:check", "iterations:each:3/3", "iterations:poll:×4")
                .anySatisfy(s -> assertThat(s).startsWith("foreach:each:∥"))
                .anySatisfy(s -> assertThat(s).startsWith("repeat:poll:↻ until iteration >= 2"))
                .anySatisfy(s -> assertThat(s).startsWith("loop-chip:↺ while iteration < 2"));
    }

    /**
     * The minimap sits in the bottom-right corner, and a graph centred in a 1280×720 window used to
     * put its last step — the END, the one a reader looks for — right under it. The fit now keeps
     * every step clear of it, and the reader can fold it away.
     */
    @Test
    void theMinimapCoversNoStepAt1280x720AndFoldsAway() {
        page.setViewportSize(1280, 720);
        var id = startProcess("ui-saga", "graph-minimap");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> "open".equals(detail.minimapState()) && !detail.stepOrderNumbers().isEmpty());
        assertThat(detail.nodesUnderMinimap()).as("no step drawn beneath the minimap").isEmpty();

        detail.foldMinimap();

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> "folded".equals(detail.minimapState()));
        assertThat(detail.nodesUnderMinimap()).as("nor beneath the button that brings it back").isEmpty();
    }

    /**
     * Hovering a step shows its card and clicking it used to close it again. A click pins the card:
     * it stays when the pointer leaves, and a second click on the step lets it go.
     */
    @Test
    void clickingAStepPinsItsCardOpen() {
        var id = startProcess("ui-greeting", "graph-pin");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");
        awaitUntil(THE_GRAPH_LAYS_OUT, () -> detail.stepOrderNumbers().size() >= 3);

        detail.clickDiagramStep("greet");
        detail.pointerAway();
        awaitUntil(Duration.ofSeconds(2), () -> detail.stepCard() != null);
        page.waitForTimeout(400);   // past the hover card's close delay
        assertThat(detail.stepCard()).as("the clicked step's card stays open").contains("Greet the user");

        detail.clickDiagramStep("greet");
        detail.pointerAway();
        awaitUntil(Duration.ofSeconds(2), () -> detail.stepCard() == null);
    }

    /** A retry reuses the step's execution, so the Steps tab says which attempt each step is on. */
    @Test
    void theStepsTabHasAnAttemptsColumn() {
        var id = startProcess("ui-greeting", "steps-attempts");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Steps");

        com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat(detail.tabShows("Attempts")).isVisible();
    }

    /** A TIMER declared in milliseconds reads as a time on its card, not as a raw number of them. */
    @Test
    void aTimerInMillisecondsReadsAsATime() {
        var id = startProcess("ui-long-running", "graph-timer");

        var detail = ui.goToProcesses().open(id);
        detail.openTab("Diagram");

        awaitUntil(THE_GRAPH_LAYS_OUT, () -> !detail.cardText("wait").isEmpty());

        assertThat(detail.cardText("wait"))
                .contains("10m")
                .doesNotContain("600000");
    }
}
