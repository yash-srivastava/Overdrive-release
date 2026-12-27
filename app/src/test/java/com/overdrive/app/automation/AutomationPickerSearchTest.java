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
    public void longCategorizedPickersAreSearchable() throws Exception {
        String source = read("src/main/assets/web/shared/automations.js");
        // Only the long categorized catalogues switch; small enums stay native.
        assertTrue(source.contains(
                "if (catalog.length > 12 && catalog.some(o => o.category))"));
        assertTrue(source.contains("createSearchableEnumInput(data, defaultValue, eventListener, catalog)"));
        // Filter matches label + category + id, every query word, accent-insensitive.
        assertTrue(source.contains("pickerMatches("));
        assertTrue(source.contains("haystack: self.optionLabel(option) + ' ' + heading + ' ' + option.id"));
        assertTrue(source.contains(".normalize('NFD')"));
        // Same grouping/order as the native categorized select.
        assertTrue(source.contains("for (const bucket of this.groupedCatalog(options))"));
        assertTrue(source.contains("const groups = self.groupedCatalog(options).map(group => {"));
    }

    @Test
    public void searchablePickerKeepsTheSelectContract() throws Exception {
        String source = read("src/main/assets/web/shared/automations.js");
        // Unset stays invalid (Save blocked); a preserved unavailable value does not.
        assertTrue(source.contains("wrapper.classList.toggle('invalid', !selected && !preserved)"));
        assertTrue(source.contains("automation.option_unavailable"));
        // Picking fires the listener, then a bubbling change for the Save gate.
        assertTrue(source.contains("eventListener(wrapper, currentValue, option)"));
        assertTrue(source.contains("wrapper.dispatchEvent(new Event('change', { bubbles: true }))"));
        // Closing without picking restores the selected label.
        assertTrue(source.contains("input.value = displayLabel();"));
        // Keyboard: arrows move, Enter picks, Escape closes.
        assertTrue(source.contains("ev.key === 'ArrowDown'"));
        assertTrue(source.contains("ev.key === 'Enter'"));
        assertTrue(source.contains("ev.key === 'Escape'"));
    }

    @Test
    public void pickerStringsAndAssetsAreWired() throws Exception {
        String en = read("src/main/assets/web/i18n/en.json");
        assertTrue(en.contains("\"picker_search_placeholder\""));
        assertTrue(en.contains("\"picker_no_matches\""));
        String page = read("src/main/assets/web/local/automations.html");
        assertTrue(page.contains("automations.js?v=av86"));
        assertTrue(page.contains("automations.css?v=av60"));
        String css = read("src/main/assets/web/shared/automations.css");
        assertTrue(css.contains(".type-picker-panel"));
        assertTrue(css.contains(".form-grid .type-picker.invalid > .type-picker-input"));
    }
}
