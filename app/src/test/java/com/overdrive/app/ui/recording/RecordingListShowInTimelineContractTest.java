package com.overdrive.app.ui.recording;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.Test;

/** The List's row menu opens a clip in the timeline in portrait, like landscape's preview button. */
public class RecordingListShowInTimelineContractTest {

    private static final String UI = "app/src/main/java/com/overdrive/app/ui/";

    @Test
    public void rowMenuOffersShowInTimelineOnlyWhenTheHostAsksForIt() throws IOException {
        String adapter = read(UI + "adapter/RecordingAdapter.kt");
        assertTrue(adapter.contains("var onShowInTimeline: ((RecordingFile) -> Unit)? = null"));
        assertTrue(adapter.contains("if (showInTimeline != null) menu.add(timelineTitle)"));
        assertTrue(adapter.contains("getString(R.string.timeline_show_in_timeline)"));
        assertTrue(adapter.contains("showInTimeline?.invoke(recording)"));

        String library = read(UI + "fragment/RecordingLibraryFragment.kt");
        assertTrue(library.contains("recordingAdapter.onShowInTimeline = onShowInTimeline"));
        assertTrue(library.contains(
                "if (::recordingAdapter.isInitialized) recordingAdapter.onShowInTimeline = value"));
    }

    @Test
    public void portraitRowsAndTheLandscapeButtonShareOneJump() throws IOException {
        String host = read(UI + "fragment/RecordingsFragment.kt");
        int wiring = host.indexOf("lib.onShowInTimeline = if (isLandscape) {");
        assertTrue(wiring > 0);
        assertTrue(host.indexOf("null", wiring) < host.indexOf("showInTimeline(it, recording)", wiring));
        assertTrue(host.contains("showInTimeline(root, recording)"));
        assertTrue(host.contains("onShowInTimeline = null"));
        // One jump implementation: the landscape button no longer inlines it.
        assertEquals(1, count(host, "TimelineLinks.timeFromFilename(recording.file.name) ?: recording.timestamp"));
        assertEquals(1, count(host, "toggle.check(R.id.btnViewTimeline)"));
    }

    private static int count(String text, String needle) {
        int n = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) n++;
        return n;
    }

    private static String read(String relative) throws IOException {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
            Path fromModule = current.resolve(relative.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) {
                return new String(Files.readAllBytes(fromModule), StandardCharsets.UTF_8);
            }
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relative);
    }
}
