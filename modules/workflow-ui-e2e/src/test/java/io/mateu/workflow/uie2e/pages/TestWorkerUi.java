package io.mateu.workflow.uie2e.pages;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * The test worker's two pages, and getting to them.
 *
 * <p>Selectors live here for the reason {@link WorkflowUi} gives: Mateu emits a fresh UUID as the
 * id of every component on every render, so the only stable handles are the custom element names
 * and the words on screen. Three things learned from the rendered page are worth writing down,
 * because none of them is guessable:
 *
 * <ul>
 *   <li>The Crud is a {@code mateu-table-crud} — a list beside an inline detail panel — not a
 *       {@code vaadin-grid}. A test that waits for a grid waits until its timeout.</li>
 *   <li>Rows are <b>buttons</b> whose accessible name is the record's id.</li>
 *   <li>Everything lives inside nested open shadow roots, so {@code document.body.innerText} shows
 *       only the page title. Role and text selectors pierce those roots; reading innerText does
 *       not, which makes a dump of the body look like an empty page.</li>
 * </ul>
 */
public class TestWorkerUi {

    private final Page page;

    public TestWorkerUi(Page page) {
        this.page = page;
    }

    /** Opens Test worker → Received tasks. */
    public TestWorkerUi goToReceivedTasks() {
        open("Received tasks");
        return this;
    }

    /** Opens Test worker → Task overrides. */
    public TestWorkerUi goToTaskOverrides() {
        open("Task overrides");
        return this;
    }

    private void open(String item) {
        // Opened and clicked with nothing in between: listing the menu's items re-renders the
        // overlay, and the click then races a submenu that is being rebuilt.
        page.getByRole(AriaRole.MENUITEM, new Page.GetByRoleOptions().setName("Test worker")).click();
        page.getByRole(AriaRole.MENUITEM, new Page.GetByRoleOptions().setName(item)).click();
        assertThat(text(item)).isVisible();
    }

    /**
     * Any text on the page — the page title, or a value in a list row.
     *
     * <p>Not an exact match, on purpose. A list row renders its title and subtitle into one text
     * node, so a row whose name is "slow charge-card down" reads as "slow charge-card down booking"
     * and an exact matcher finds nothing.
     *
     * <p>There is no {@code openRow} counterpart: the Received-tasks Crud is {@code @NotEditable}, so
     * clicking a row opens no detail, and doing it churned the grid mid-render and made the last
     * columns flake. Every field is a column, so the values are read from the list directly.
     */
    public Locator text(String value) {
        return page.getByText(value).first();
    }

    /** The buttons the page offers, which is how "this page cannot create records" is asserted. */
    public Locator button(String label) {
        return page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(label));
    }

    /**
     * The field names the current listing renders as columns, in order.
     *
     * <p>Read from the grid's own {@code vaadin-grid-column} elements and their {@code path}, not
     * from the header cells: a grid materialises cell content only for what is on screen, so
     * counting rendered headers counts what fits in the viewport rather than what the listing has.
     * That difference is the whole point here — {@code @HiddenInList} is invisible to every Java
     * test, and a listing that has quietly grown a dozen columns looks fine to all of them.
     */
    @SuppressWarnings("unchecked")
    public java.util.List<String> listedColumns() {
        // Waits rather than samples, like every other assertion here: the grid is rendered after
        // the page title it is on, so reading straight after navigating reads an empty grid.
        // polled from here, not page.waitForFunction: a string predicate is eval'd in the page, which
        // the engine's Content-Security-Policy (no 'unsafe-eval') refuses
        long deadline = System.currentTimeMillis() + 10_000;
        while (((Number) page.evaluate("() => (" + COLUMN_PATHS + ")().length")).intValue() == 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("the overrides listing shows no columns");
            }
            page.waitForTimeout(100);
        }
        return (java.util.List<String>) page.evaluate("""
                () => {
                  const out = [];
                  const walk = (root, depth) => {
                    if (depth > 14 || !root) return;
                    for (const el of root.querySelectorAll('*')) {
                      if (/^vaadin-grid-(sort-)?column$/.test(el.tagName.toLowerCase())) {
                        const path = el.getAttribute('path');
                        if (path) out.push(path);
                      }
                      if (el.shadowRoot) walk(el.shadowRoot, depth + 1);
                    }
                  };
                  walk(document, 0);
                  return out;
                }
                """);
    }

    /** The one reader, shared by the wait and the read so they cannot disagree. */
    private static final String COLUMN_PATHS = """
            () => {
              const out = [];
              const walk = (root, depth) => {
                if (depth > 14 || !root) return;
                for (const el of root.querySelectorAll('*')) {
                  if (/^vaadin-grid-(sort-)?column$/.test(el.tagName.toLowerCase())) {
                    const path = el.getAttribute('path');
                    if (path) out.push(path);
                  }
                  if (el.shadowRoot) walk(el.shadowRoot, depth + 1);
                }
              };
              walk(document, 0);
              return out;
            }
            """;
}
