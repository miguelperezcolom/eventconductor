package io.mateu.workflow.uie2e;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.uie2e.support.AbstractUiE2eTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * UI-FORM-NEW — a form definition created through "New". Its field form had no Id input (Mateu took the row's
 * id for one the store assigns), and a field without an id is refused, so no form could be created there.
 */
class NewFormJourneyTest extends AbstractUiE2eTest {

    @Autowired FormRepository forms;

    @Test
    void a_form_with_a_field_can_be_created_through_new() {
        page.navigate("http://localhost:" + port + "/_forms-admin");
        button("New").click();
        input("Name").fill("Refund approval");
        button("Add row").click();

        input("Id").fill("reason");
        input("Label").fill("Reason");
        page.locator("vaadin-select, vaadin-combo-box").filter(new com.microsoft.playwright.Locator.FilterOptions()
                .setHasText("Data type")).first().click();
        page.getByRole(AriaRole.OPTION, new Page.GetByRoleOptions().setName(
                java.util.regex.Pattern.compile("^string$", java.util.regex.Pattern.CASE_INSENSITIVE))).first().click();
        // Two Save buttons while the field form is open: the page's, then the field's.
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Save").setExact(true)).nth(1).click();
        assertThat(page.locator("vaadin-grid-cell-content").getByText("reason", new com.microsoft.playwright.Locator.GetByTextOptions()
                .setExact(true)).first()).isVisible();
        button("Save").click();

        awaitUntil(Duration.ofSeconds(10), () -> !created().isEmpty());
        org.assertj.core.api.Assertions.assertThat(created().getFirst().fields())
                .extracting(io.mateu.workflow.domain.Field::id).containsExactly("reason");
    }

    private java.util.List<io.mateu.workflow.domain.Form> created() {
        return forms.findAll().stream().filter(form -> "Refund approval".equals(form.name())).toList();
    }

    private com.microsoft.playwright.Locator input(String name) {
        return page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName(name).setExact(true)).first();
    }

    private com.microsoft.playwright.Locator button(String name) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(name).setExact(true)).first();
    }
}
