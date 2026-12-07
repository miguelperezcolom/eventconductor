package io.mateu.workflow.uie2e;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import io.mateu.workflow.uie2e.support.AbstractUiE2eTest;
import org.junit.jupiter.api.Test;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * The Integrations menu: pages the iPaaS modules contribute to the shell
 * ({@code ConsoleMenuEntry}) rather than fields the engine declares. Proven here because the
 * contribution is a link built at runtime, and only a browser shows that it lands on the page.
 */
class IntegrationsJourneyTest extends AbstractUiE2eTest {

    @Test
    void theIntegrationsMenuLeadsToTheConnectorsTheEngineLoaded() {
        page.getByRole(AriaRole.MENUITEM, new Page.GetByRoleOptions().setName("Integrations")).click();
        page.getByRole(AriaRole.MENUITEM, new Page.GetByRoleOptions().setName("Connectors")).click();

        assertThat(page).hasURL(java.util.regex.Pattern.compile(".*/integrations/connectors$"));
        assertThat(cell("GitHub")).isVisible();
    }

    @Test
    void theConnectorsPageAnswersAtItsRoute() {
        page.navigate("http://localhost:" + port + "/integrations/connectors");

        assertThat(cell("GitHub")).isVisible();
        assertThat(cell("https://api.github.com")).isVisible();
    }

    @Test
    void theIntegrationsMenuOffersThePagesOfTheModulesOnTheClasspath() {
        page.getByRole(AriaRole.MENUITEM, new Page.GetByRoleOptions().setName("Integrations")).click();
        var items = page.locator("vaadin-menu-bar-item");
        items.first().waitFor();
        org.assertj.core.api.Assertions.assertThat(items.allInnerTexts().stream().map(String::trim)
                        .filter(text -> !text.isBlank()).toList())
                .containsExactly("Credentials", "OAuth2 apps", "Connectors", "Polling");
    }

    /**
     * UI-CREDENTIALS — a credential created, shown and disabled from the browser, its secret never shown back.
     */
    @Test
    void aCredentialIsCreatedAndDisabledFromTheBrowser() {
        var name = "ui-token-" + System.nanoTime();
        page.navigate("http://localhost:" + port + "/integrations/credentials");
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("New")).first().click();

        page.getByRole(AriaRole.TEXTBOX, new Page.GetByRoleOptions().setName("Name")).first().fill(name);
        page.getByLabel("Type").first().click();
        page.getByRole(AriaRole.OPTION, new Page.GetByRoleOptions().setName("bearer")).first().click();
        page.getByLabel("Hosts").first().fill("api.example.com");
        page.getByLabel("Token").first().fill("s3cr3t-value");
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Save")).first().click();

        assertThat(page.getByText("Credential " + name).first()).isVisible();
        assertThat(page.getByText("Active").first()).isVisible();
        assertThat(page.getByLabel("Hosts").first()).containsText("api.example.com");
        assertThat(page.getByText("s3cr3t-value")).hasCount(0);

        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Disable")).first().click();
        page.locator("button").filter(new com.microsoft.playwright.Locator.FilterOptions().setHasText("Disable")).last().click();
        assertThat(page.getByText("Disabled").first()).isVisible();
        assertThat(page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Enable")).first()).isVisible();
    }

    @Test
    void thePollingPageAnswersAtItsRoute() {
        page.navigate("http://localhost:" + port + "/integrations/polling");
        assertThat(page.locator("vaadin-grid").first()).isVisible();
    }

    /** A grid cell holding the text (see ProcessesPage.rowContaining for why cells, not rows). */
    private com.microsoft.playwright.Locator cell(String text) {
        return page.locator("vaadin-grid").first().locator("vaadin-grid-cell-content")
                .filter(new com.microsoft.playwright.Locator.FilterOptions().setHasText(text)).first();
    }
}
