package com.overdrive.app.daemon;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The recordings watcher must not subscribe to MODIFY: it fires on every write
 * of the clip being recorded (.mp4.tmp) and of each sidecar, and nothing acts on
 * it. Clips are indexed on CLOSE_WRITE/MOVED_TO and dropped on DELETE/MOVED_FROM;
 * sidecars refresh on CLOSE_WRITE (direct write) or MOVED_TO (atomic rename).
 */
public class RecordingsIndexWatcherMaskTest {

    private static final String WATCHER =
            "app/src/main/java/com/overdrive/app/daemon/RecordingsIndexFileWatcher.java";

    @Test
    public void maskKeepsTheEventsTheIndexUsesAndDropsModify() throws Exception {
        String src = read(WATCHER);
        int start = src.indexOf("private static final int EVENT_MASK =");
        assertTrue(start > 0);
        String mask = src.substring(start, src.indexOf(";", start));
        assertTrue(mask.contains("FileObserver.MOVED_TO"));
        assertTrue(mask.contains("FileObserver.DELETE"));
        assertTrue(mask.contains("FileObserver.MOVED_FROM"));
        assertTrue(mask.contains("FileObserver.CLOSE_WRITE"));
        assertFalse(mask.contains("MODIFY"));
    }

    @Test
    public void sidecarRefreshWaitsForCloseOrRename() throws Exception {
        String src = read(WATCHER);
        int handler = src.indexOf("private static void handleEvent(");
        assertTrue(handler > 0);
        String body = src.substring(handler, src.indexOf("\n    }\n", handler));
        assertTrue(body.contains(
                "(action & (FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO)) != 0"));
        assertFalse(body.contains("MODIFY"));
    }

    private static String read(String relative) throws Exception {
        Path p = Paths.get(relative);
        if (!Files.exists(p)) p = Paths.get("..").resolve(relative);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }
}
