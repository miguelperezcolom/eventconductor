package io.mateu.workflow.uie2e;

import com.microsoft.playwright.options.AriaRole;
import io.mateu.workflow.uie2e.pages.TestWorkerUi;
import io.mateu.workflow.uie2e.support.AbstractUiE2eTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * UI-OVERRIDE-NEW — creating a canned reply in the browser.
 *
 * <p>Half of what the test worker's UI is for. A process you cannot edit gets its scenario from an
 * override, and an override is created here; the guide sends people to this page by name.
 */
class NewOverrideFormJourneyTest extends AbstractUiE2eTest {

    @Autowired
    io.mateu.testworker.application.TaskOverrideStore taskOverrides;

    /**
     * Short on purpose, and kept short now that the form opens.
     *
     * <p>This started as the reproduction of a hang: Mateu rendered the record's three nullable
     * numeric fields as {@code vaadin-integer-field}, a null arrived as {@code NaN}, the field
     * cleared itself, the clear counted as a change, and it was set again — the page never became
     * usable. Fixed in Mateu 3.0-alpha.294, which is what enabled this test.
     *
     * <p>A short timeout is the guard against it coming back: the form either appears in a couple of
     * seconds or it is not coming, and a generous timeout would turn its return into a slow suite
     * rather than a failing test.
     */
    private static final double A_FORM_SHOULD_APPEAR_BY_NOW = 8_000;

    @Test
    void a_canned_reply_can_be_created_in_the_browser() {
        var worker = new TestWorkerUi(page).goToTaskOverrides();

        worker.button("New").first().click();

        // The form, not the route: the URL resolves either way, which is what makes the hang look
        // like slowness rather than a defect.
        assertThat(page.getByRole(AriaRole.BUTTON, new com.microsoft.playwright.Page.GetByRoleOptions()
                .setName("Save")))
                .isVisible(new com.microsoft.playwright.assertions.LocatorAssertions.IsVisibleOptions()
                        .setTimeout(A_FORM_SHOULD_APPEAR_BY_NOW));
    }
    /**
     * The override's variables and log lines are typed in the grids' own rows: "+" adds a row to fill
     * in, no form opens beside the grid, and a row left empty is not saved.
     */
    @Test
    void the_variables_and_log_lines_are_typed_in_the_grids() {
        var worker = new TestWorkerUi(page).goToTaskOverrides();
        worker.button("New").first().click();
        var save = page.getByRole(AriaRole.BUTTON, new com.microsoft.playwright.Page.GetByRoleOptions().setName("Save"));
        assertThat(save).isVisible(new com.microsoft.playwright.assertions.LocatorAssertions.IsVisibleOptions()
                .setTimeout(A_FORM_SHOULD_APPEAR_BY_NOW));

        page.locator("vaadin-text-field[label='Name'] input").first().fill("in-row override");

        // The two grids, in the order the record declares them: variables, then logs.
        var adds = page.locator("vaadin-button:has(vaadin-icon[icon='vaadin:plus'])");
        var grids = page.locator("vaadin-grid");
        var variableCells = grids.nth(grids.count() - 2).locator("input:not([type=checkbox]):visible");
        adds.nth(adds.count() - 2).click();
        assertThat(variableCells).hasCount(2);
        variableCells.nth(0).fill("bookingId");
        variableCells.nth(1).fill("BK-1");
        variableCells.nth(1).press("Tab");
        // A second row, left empty: it is not a variable.
        adds.nth(adds.count() - 2).click();
        assertThat(variableCells).hasCount(4);

        var logMessages = grids.last().locator("vaadin-text-field input:visible, input[type=text]:visible");
        adds.last().click();
        logMessages.first().fill("checking inventory");
        logMessages.first().press("Tab");

        save.first().click();

        awaitUntil(java.time.Duration.ofSeconds(10), () -> taskOverrides.findAll().stream()
                .anyMatch(o -> "in-row override".equals(o.name())));
        var stored = taskOverrides.findAll().stream().filter(o -> "in-row override".equals(o.name()))
                .findFirst().orElseThrow();
        org.assertj.core.api.Assertions.assertThat(stored.variables())
                .containsExactly(new io.mateu.workflow.dtos.Variable("bookingId", "BK-1"));
        org.assertj.core.api.Assertions.assertThat(stored.logs())
                .extracting(io.mateu.testworker.domain.LogLine::message)
                .containsExactly("checking inventory");
    }
}
