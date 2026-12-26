package com.overdrive.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.ui.navigation.NavigationRailCatalog;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

public class NavigationRailLayoutParityTest {
    private static final Pattern DESTINATION_ID =
            Pattern.compile("android:id=\"@\\+id/(railDest\\w+)\"");
    private static final Pattern SECTION_ID =
            Pattern.compile("android:id=\"@\\+id/(railSection\\w+)\"");
    private static final Pattern ROW_ID =
            Pattern.compile("android:id=\"@\\+id/(rail(?:Dest|Section)\\w+)\"");

    @Test
    public void portraitAndLandscapeExposeTheSameDestinationRows() throws Exception {
        Set<String> portrait = destinationIds(
                readProjectFile("src/main/res/layout/activity_main_new.xml"));
        Set<String> landscape = destinationIds(
                readProjectFile("src/main/res/layout-land/activity_main_new.xml"));

        assertEquals(portrait, landscape);
        assertTrue(portrait.containsAll(Arrays.asList(
                "railDestDashboard",
                "railDestAssistant",
                "railDestLive",
                "railDestRecordings",
                "railDestParking",
                "railDestVehicle",
                "railDestProximity",
                "railDestSeatPositions",
                "railDestProjection",
                "railDestTrips",
                "railDestCharging",
                "railDestMaintenance",
                "railDestAutomations",
                "railDestKeyMapping",
                "railDestIntegrations",
                "railDestRoadSense",
                "railDestMap",
                "railDestModuleFaults",
                "railDestNetwork",
                "railDestDiagnostics",
                "railDestSettings",
                "railDestAbout"
        )));
    }

    /**
     * Header order is what files each row under a category, so the two
     * orientations have to interleave them identically, not merely declare the
     * same set. MainActivity.railSections tracks this order.
     */
    @Test
    public void portraitAndLandscapeGroupRowsUnderTheSameHeaders() throws Exception {
        String portrait = readProjectFile("src/main/res/layout/activity_main_new.xml");
        String landscape = readProjectFile("src/main/res/layout-land/activity_main_new.xml");

        assertEquals(railRowOrder(portrait), railRowOrder(landscape));
        assertEquals(Arrays.asList(
                "railSectionCameras",
                "railSectionControls",
                "railSectionDriving",
                "railSectionAutomation",
                "railSectionSystem"
        ), new ArrayList<>(matches(SECTION_ID, portrait)));
    }

    @Test
    public void proximityOpensItsOwnCanonicalWebViewDestination() throws Exception {
        String navigation = readProjectFile("src/main/res/navigation/nav_graph.xml");
        String activity = readProjectFile(
                "src/main/java/com/overdrive/app/ui/MainActivity.kt");
        String catalog = readProjectFile(
                "src/main/java/com/overdrive/app/ui/navigation/NavigationRailCatalog.kt");

        Matcher fragment = Pattern.compile(
                "<fragment\\s+android:id=\"@\\+id/remoteAccessFragment\"[\\s\\S]*?</fragment>")
                .matcher(navigation);
        assertTrue("Proximity has a destination", fragment.find());
        assertTrue(fragment.group().contains(
                "android:name=\"com.overdrive.app.ui.fragment.WebViewFragment\""));
        assertTrue(fragment.group().contains("android:defaultValue=\"/remote-access\""));

        String vehicle = railItem(activity, "VEHICLE");
        String proximity = railItem(activity, "PROXIMITY");
        assertFalse("Vehicle must not capture Proximity selection",
                vehicle.contains("R.id.remoteAccessFragment"));
        assertTrue(proximity.contains("R.id.railDestProximity"));
        assertTrue(proximity.contains("R.id.remoteAccessFragment"));
        assertTrue("Appearance offers the independent destination",
                catalog.contains("NavigationRailOption(PROXIMITY,"));
        String topLevel = activity.substring(
                activity.indexOf("appBarConfiguration = AppBarConfiguration("),
                activity.indexOf("setupActionBarWithNavController("));
        assertTrue("Proximity is a top-level page, without a child-only back arrow",
                topLevel.contains("R.id.remoteAccessFragment"));

        for (String layout : Arrays.asList(
                "src/main/res/layout/activity_main_new.xml",
                "src/main/res/layout-land/activity_main_new.xml")) {
            List<String> rows = railRowOrder(readProjectFile(layout));
            int proximityIndex = rows.indexOf("railDestProximity");
            assertTrue(layout, proximityIndex > rows.indexOf("railSectionControls"));
            assertTrue(layout, proximityIndex < rows.indexOf("railSectionDriving"));
        }
    }

    @Test
    public void maintenanceOpensItsOwnCanonicalWebViewDestination() throws Exception {
        String navigation = readProjectFile("src/main/res/navigation/nav_graph.xml");
        String activity = readProjectFile(
                "src/main/java/com/overdrive/app/ui/MainActivity.kt");
        String catalog = readProjectFile(
                "src/main/java/com/overdrive/app/ui/navigation/NavigationRailCatalog.kt");

        Matcher fragment = Pattern.compile(
                "<fragment\\s+android:id=\"@\\+id/maintenanceFragment\"[\\s\\S]*?</fragment>")
                .matcher(navigation);
        assertTrue("Maintenance has a destination", fragment.find());
        assertTrue(fragment.group().contains(
                "android:name=\"com.overdrive.app.ui.fragment.WebViewFragment\""));
        assertTrue(fragment.group().contains("android:defaultValue=\"/maintenance\""));

        String maintenance = railItem(activity, "MAINTENANCE");
        assertTrue(maintenance.contains("R.id.railDestMaintenance"));
        assertTrue(maintenance.contains("R.id.maintenanceFragment"));
        assertTrue("Appearance offers the destination",
                catalog.contains("NavigationRailOption(MAINTENANCE,"));
        String topLevel = activity.substring(
                activity.indexOf("appBarConfiguration = AppBarConfiguration("),
                activity.indexOf("setupActionBarWithNavController("));
        assertTrue("Maintenance is a top-level page, without a child-only back arrow",
                topLevel.contains("R.id.maintenanceFragment"));

        for (String layout : Arrays.asList(
                "src/main/res/layout/activity_main_new.xml",
                "src/main/res/layout-land/activity_main_new.xml")) {
            List<String> rows = railRowOrder(readProjectFile(layout));
            int maintenanceIndex = rows.indexOf("railDestMaintenance");
            assertTrue(layout, maintenanceIndex > rows.indexOf("railDestCharging"));
            assertTrue(layout, maintenanceIndex < rows.indexOf("railSectionDriving"));
        }
    }

    /**
     * The wordmark and the collapse row frame the scroller rather than riding
     * inside it: a long destination list would otherwise scroll the collapse
     * affordance out of reach.
     */
    @Test
    public void bothOrientationsFrameTheScrollerWithBrandAndCollapseRow()
            throws Exception {
        String[] layouts = {
                "src/main/res/layout/activity_main_new.xml",
                "src/main/res/layout-land/activity_main_new.xml"
        };
        for (String layout : layouts) {
            String xml = readProjectFile(layout);
            int brand = xml.indexOf("android:id=\"@+id/railBrand\"");
            int scroller = xml.indexOf("android:id=\"@+id/navigationRailScroll\"");
            int scrollerEnd = xml.indexOf(
                    "</com.overdrive.app.ui.widget.SwipeExpandableRailScrollView>");
            int collapseRow = xml.indexOf("android:id=\"@+id/railCollapseRow\"");

            assertTrue(layout, xml.contains("android:id=\"@+id/navigationRailContainer\""));
            assertTrue(layout, brand >= 0 && brand < scroller);
            assertTrue(layout, collapseRow > scrollerEnd && scrollerEnd > 0);
        }
    }

    @Test
    public void advancedSystemRailKeepsNotificationsNetworkDiagnosticsOrder() throws Exception {
        for (String layout : new String[] {
                "src/main/res/layout/activity_main_new.xml",
                "src/main/res/layout-land/activity_main_new.xml"
        }) {
            List<String> rows = railRowOrder(readProjectFile(layout));
            int notifications = rows.indexOf("railDestNotifications");
            int moduleFaults = rows.indexOf("railDestModuleFaults");
            int network = rows.indexOf("railDestNetwork");
            int diagnostics = rows.indexOf("railDestDiagnostics");
            assertTrue(layout, notifications >= 0 && moduleFaults > notifications
                    && network > moduleFaults && diagnostics > network);
        }
    }

    @Test
    public void simpleModeModuleFaultsRailOpensTheModuleFaultsDestination() throws Exception {
        String activity = readProjectFile(
                "src/main/java/com/overdrive/app/ui/MainActivity.kt");
        String moduleFaults = railItem(activity, "MODULE_FAULTS");
        assertTrue(moduleFaults.contains("R.id.railDestModuleFaults"));
        assertTrue(moduleFaults.contains("R.id.moduleFaultsFragment"));
        assertTrue(moduleFaults.contains("simpleOnly = true"));
        assertTrue(moduleFaults.contains("R.string.diagnostics_section_module_faults"));
        String diagnostics = railItem(activity, "DIAGNOSTICS");
        assertTrue(diagnostics.contains("R.id.diagnosticsFragment"));
        Matcher advancedKeys = Pattern.compile(
                "val advancedKeys: Set<String>\\s*=\\s*setOf\\(([^)]*)\\)")
                .matcher(readProjectFile(
                        "src/main/java/com/overdrive/app/ui/navigation/NavigationRailCatalog.kt"));
        assertTrue(advancedKeys.find());
        String keys = advancedKeys.group(1);
        assertTrue(keys.contains("DIAGNOSTICS"));
        assertFalse(keys.contains("MODULE_FAULTS"));
    }

    @Test
    public void simpleRailHidesTheRowsWhoseWebPagesAreAdvanced() throws Exception {
        String shell = readProjectFile("src/main/assets/web/shared/app-shell.js");
        Map<String, String> pages = new LinkedHashMap<>();
        pages.put(NavigationRailCatalog.ASSISTANT, "assistant.html");
        pages.put(NavigationRailCatalog.AUTOMATIONS, "automations.html");
        pages.put(NavigationRailCatalog.KEY_MAPPING, "key-mapping.html");
        pages.put(NavigationRailCatalog.ROAD_SENSE, "road-sense.html");
        pages.put(NavigationRailCatalog.MAP, "road-sense.html");
        pages.put(NavigationRailCatalog.NETWORK, "network.html");
        Set<String> advancedKeys = NavigationRailCatalog.INSTANCE.getAdvancedKeys();
        assertTrue(advancedKeys.contains(NavigationRailCatalog.DIAGNOSTICS));
        assertFalse(advancedKeys.contains(NavigationRailCatalog.MODULE_FAULTS));
        assertEquals(pages.keySet(), advancedKeys.stream()
                .filter(k -> !NavigationRailCatalog.DIAGNOSTICS.equals(k))
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)));
        for (String href : pages.values()) {
            assertTrue(href, shell.contains("href: '" + href + "', advanced: true"));
        }
        // Drivers see module faults in Simple on web; the native Diagnostics hub stays Advanced.
        assertFalse(shell.contains("href: 'module-faults.html', advanced: true"));
        assertTrue(shell.contains("href: 'module-faults.html'"));
    }

    private static Set<String> destinationIds(String xml) {
        return matches(DESTINATION_ID, xml);
    }

    private static String railItem(String activity, String key) {
        int start = activity.indexOf("RailItem(NavigationRailCatalog." + key + ",");
        assertTrue("Rail binds " + key, start >= 0);
        int end = activity.indexOf("RailItem(", start + 8);
        return activity.substring(start, end < 0 ? activity.length() : end);
    }

    /** Destination and header ids in declaration order. */
    private static List<String> railRowOrder(String xml) {
        List<String> ids = new ArrayList<>();
        Matcher matcher = ROW_ID.matcher(xml);
        while (matcher.find()) ids.add(matcher.group(1));
        return ids;
    }

    private static Set<String> matches(Pattern pattern, String xml) {
        Set<String> ids = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(xml);
        while (matcher.find()) ids.add(matcher.group(1));
        return ids;
    }

    private static String readProjectFile(String relativePath) throws Exception {
        Path current = Paths.get("").toAbsolutePath();
        Path fromModule = current.resolve(relativePath);
        Path file = Files.exists(fromModule)
                ? fromModule
                : current.resolve("app").resolve(relativePath);
        if (!Files.exists(file)) {
            throw new AssertionError("Could not locate project file: " + relativePath);
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
