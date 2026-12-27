package com.overdrive.app.automation;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class AutomationPickerSearchTest {

    private static String read(String relative) throws Exception {
        return new String(Files.readAllBytes(Path.of(relative)), StandardCharsets.UTF_8);
    }

    @Test
    public void longCategorizedPickersGetASearchList() throws Exception {
        String source = read("src/main/assets/web/shared/automations.js");
        // Only the long grouped lists; short enums like on/off stay as they are.
        assertTrue(source.contains(
                "if (catalog.length > 12 && catalog.some(o => o.category))"));
        assertTrue(source.contains("return this.wrapSearchableEnumInput(selector, catalog);"));
        // Filter matches label + category + id, every query word, accent-insensitive
        // with the same folding as `norm` in shared/search.js (d-with-stroke included).
        assertTrue(source.contains("pickerMatches("));
        assertTrue(source.contains("haystack: self.optionLabel(option) + ' ' + heading + ' ' + option.id"));
        assertTrue(source.contains(".normalize('NFD')"));
        assertTrue(source.contains("return x.replace(/\u0111/g, 'd');"));
        // Same grouping/order as the native categorized select.
        assertTrue(source.contains("for (const bucket of this.groupedCatalog(options))"));
        assertTrue(source.contains("const groups = self.groupedCatalog(options).map(group => {"));
    }

    @Test
    public void dropdownStaysTheRealField() throws Exception {
        String source = read("src/main/assets/web/shared/automations.js");
        // Picking from the search list sets the dropdown and fires its change, so
        // saving, the "not set yet" .invalid check and "(unavailable)" values keep
        // working through createEnumInput's existing logic.
        assertTrue(source.contains("selector.value = option.id;"));
        assertTrue(source.contains("selector.dispatchEvent(new Event('change', { bubbles: true }))"));
        assertTrue(source.contains("automation.option_unavailable"));
        // Keyboard: arrows move, Enter picks, Escape closes without changing.
        assertTrue(source.contains("ev.key === 'ArrowDown'"));
        assertTrue(source.contains("ev.key === 'Enter'"));
        assertTrue(source.contains("ev.key === 'Escape'"));
    }

    @Test
    public void pickerStringsAndAssetsAreWired() throws Exception {
        String en = read("src/main/assets/web/i18n/en.json");
        assertTrue(en.contains("\"picker_search_label\""));
        assertTrue(en.contains("\"picker_search_placeholder\""));
        assertTrue(en.contains("\"picker_no_matches\""));
        String page = read("src/main/assets/web/local/automations.html");
        assertTrue(page.contains("automations.js?v=av86"));
        assertTrue(page.contains("automations.css?v=av60"));
        String css = read("src/main/assets/web/shared/automations.css");
        assertTrue(css.contains(".type-picker-panel"));
        assertTrue(css.contains(".form-grid .type-picker > .type-picker-search-btn"));
    }
}
