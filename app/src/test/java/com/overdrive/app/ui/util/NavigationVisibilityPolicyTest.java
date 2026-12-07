package com.overdrive.app.ui.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Test;

public class NavigationVisibilityPolicyTest {
    private final Set<String> known =
            new LinkedHashSet<>(Arrays.asList("live", "recordings", "trips"));

    @Test
    public void missingPreference_preservesCurrentCatalog() {
        assertEquals(known, NavigationVisibilityPolicy.resolve(null, known));
    }

    @Test
    public void unknownAndRemovedKeys_areIgnored() {
        Set<String> stored =
                new LinkedHashSet<>(Arrays.asList("recordings", "removed_destination"));
        assertEquals(
                Collections.singleton("recordings"),
                NavigationVisibilityPolicy.resolve(stored, known)
        );
    }

    @Test
    public void visibilityUpdate_cannotPersistUnknownKeys() {
        Set<String> current = new LinkedHashSet<>(Arrays.asList("live", "unknown"));
        assertEquals(
                Collections.singleton("live"),
                NavigationVisibilityPolicy.setVisible(current, "unknown", true, known)
        );
    }

    @Test
    public void visibilityUpdate_addsAndRemovesKnownKeys() {
        Set<String> current = new LinkedHashSet<>(Arrays.asList("live", "recordings"));
        Set<String> hidden =
                NavigationVisibilityPolicy.setVisible(current, "live", false, known);
        assertEquals(Collections.singleton("recordings"), hidden);

        Set<String> restored =
                NavigationVisibilityPolicy.setVisible(hidden, "trips", true, known);
        assertEquals(
                new LinkedHashSet<>(Arrays.asList("recordings", "trips")),
                restored
        );
    }

    @Test
    public void newProximityIsDiscoverableWithoutRestoringItemsTheUserHid() {
        Set<String> catalog =
                new LinkedHashSet<>(Arrays.asList("vehicle", "trips", "proximity"));
        Set<String> seenBeforeUpdate =
                new LinkedHashSet<>(Arrays.asList("vehicle", "trips"));
        Set<String> stored = Collections.singleton("vehicle");
        assertEquals(
                new LinkedHashSet<>(Arrays.asList("vehicle", "proximity")),
                NavigationVisibilityPolicy.resolveWithNewDefaults(
                        stored, catalog, seenBeforeUpdate)
        );
        assertEquals(
                Collections.singleton("vehicle"),
                NavigationVisibilityPolicy.resolveWithNewDefaults(stored, catalog, catalog)
        );
    }

    @Test
    public void withoutSimple_rowRuleIsUnchanged() {
        boolean[] values = {false, true};
        for (boolean fixed : values) {
            for (boolean pinned : values) {
                for (boolean active : values) {
                    assertEquals(fixed || pinned || active,
                            NavigationVisibilityPolicy.isRowVisible(fixed, pinned, active, false));
                }
            }
        }
    }

    @Test
    public void simpleMasksPinnedAdvancedRows_butNeverTheCurrentOrFixedOne() {
        assertFalse(NavigationVisibilityPolicy.isRowVisible(false, true, false, true));
        assertTrue(NavigationVisibilityPolicy.isRowVisible(false, true, true, true));
        assertTrue(NavigationVisibilityPolicy.isRowVisible(false, false, true, true));
        assertTrue(NavigationVisibilityPolicy.isRowVisible(true, false, false, true));
        assertFalse(NavigationVisibilityPolicy.isRowVisible(false, false, false, true));
    }

    @Test
    public void simpleMeansNewInterfaceWithoutAdvanced() throws Exception {
        assertFalse(NavigationVisibilityPolicy.isSimple(null));
        assertFalse(NavigationVisibilityPolicy.isSimple(new JSONObject()));
        assertTrue(NavigationVisibilityPolicy.isSimple(new JSONObject().put("newInterface", true)));
        assertFalse(NavigationVisibilityPolicy.isSimple(
                new JSONObject().put("newInterface", true).put("advanced", true)));
        assertFalse(NavigationVisibilityPolicy.isSimple(new JSONObject().put("advanced", true)));
    }
}
