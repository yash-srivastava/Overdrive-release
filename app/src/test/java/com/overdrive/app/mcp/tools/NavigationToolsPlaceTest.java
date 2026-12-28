package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.overdrive.app.mcp.McpArgs;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** A saved place's name as list_saved_places lists it is always one set_destination(place) finds. */
public class NavigationToolsPlaceTest {

    private static String repeat(char c, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(c);
        return b.toString();
    }

    private static List<String> savedNames() {
        return new ArrayList<String>(Arrays.asList(
                "Home",
                "home",
                "Work",
                "  Mum's   place ",
                "Gym\n(Ponsonby)",
                "Caf\u00E9 \u6771\u4EAC\u99C5",
                "\u202EevilHome",
                "A\u200B B\u00AD",
                "x\u2028y\u2029z",
                "\uD83D\uDE97 Car park \uD83C\uDD7F\uFE0F",
                "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Family",
                repeat('a', 150),
                repeat('b', 99) + "\uD83D\uDE97 after the cut",
                repeat('c', 100),
                "UPPER case",
                "   ",
                "\u200B\u2066"));
    }

    @Test
    public void everyListedNameResolves() throws Exception {
        List<String> names = savedNames();
        int listedCount = 0;
        for (int i = 0; i < names.size(); i++) {
            String listed = ReadFormat.placeName(names.get(i));
            if (listed == null) continue; // not listed at all
            listedCount++;
            NavigationTools.Request r = NavigationTools.parse(new JSONObject().put("place", listed));
            assertEquals(NavigationTools.FROM_PLACE, r.from);
            int found = NavigationTools.findPlace(names, r.place);
            assertTrue(listed, found >= 0);
            // The first saved name with that listing wins (the car's own saved places come first).
            assertTrue(listed, found <= i);
            assertEquals(listed.toLowerCase(Locale.ROOT),
                    ReadFormat.placeName(names.get(found)).toLowerCase(Locale.ROOT));
        }
        assertEquals(names.size() - 2, listedCount);
    }

    @Test
    public void caseAndSpacingDoNotMatterButTheNameDoes() throws Exception {
        List<String> names = savedNames();
        assertEquals(0, NavigationTools.findPlace(names, "HOME"));
        assertEquals(3, NavigationTools.findPlace(names, "mum's place"));
        assertEquals(4, NavigationTools.findPlace(names, "gym (ponsonby)"));
        assertEquals(6, NavigationTools.findPlace(names, "evilhome"));
        assertEquals(-1, NavigationTools.findPlace(names, "Hom"));
        assertEquals(-1, NavigationTools.findPlace(names, "Home Work"));
    }

    @Test
    public void aLongNameIsFoundByItsListedFormOnly() throws Exception {
        List<String> names = savedNames();
        assertEquals(100, ReadFormat.placeName(repeat('a', 150)).length());
        assertEquals(11, NavigationTools.findPlace(names, repeat('a', 100)));
        // Cut before a character, never through it.
        assertEquals(repeat('b', 99), ReadFormat.placeName(names.get(12)));
        assertEquals(12, NavigationTools.findPlace(names, repeat('b', 99)));
        assertEquals(13, NavigationTools.findPlace(names, repeat('c', 100)));
        // The argument has the same cap.
        try {
            NavigationTools.parse(new JSONObject().put("place", repeat('a', 101)));
            fail("a name longer than any listed one is refused");
        } catch (McpArgs.Invalid expected) {
            assertTrue(expected.getMessage().contains("longer than 100"));
        }
        assertEquals(ReadFormat.PLACE_NAME_MAX, NavigationTools.MAX_PLACE_NAME);
    }

    @Test
    public void namesThatAreNotListedNeverMatch() throws Exception {
        List<String> names = savedNames();
        assertNull(ReadFormat.placeName(names.get(15)));
        assertNull(ReadFormat.placeName(names.get(16)));
        assertEquals(-1, NavigationTools.findPlace(names, " "));
        assertEquals(-1, NavigationTools.findPlace(names, "\u200B"));
        assertEquals(-1, NavigationTools.findPlace(names, null));
    }

    @Test
    public void notFoundListsNamesAsListSavedPlacesDoes() throws Exception {
        List<String> names = savedNames();
        org.json.JSONArray listed = NavigationTools.namesJson(names);
        for (int i = 0; i < listed.length(); i++) {
            String n = listed.getString(i);
            assertTrue(n, NavigationTools.findPlace(names, n) >= 0);
        }
        // "home" is "Home" listed again; the two blank names are not listed.
        assertEquals(names.size() - 3, listed.length());
    }
}
