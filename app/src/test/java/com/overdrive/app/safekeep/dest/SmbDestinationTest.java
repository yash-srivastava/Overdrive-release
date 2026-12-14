package com.overdrive.app.safekeep.dest;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class SmbDestinationTest {
    @Test
    public void normalizesShareRelativePaths() {
        assertEquals("", SmbDestination.relative(""));
        assertEquals("Car\\Events\\clip.mp4", SmbDestination.relative("/Car/Events/clip.mp4"));
        assertEquals("Car\\Trips", SmbDestination.relative("Car\\Trips"));
    }

    @Test
    public void rejectsTraversalAndWindowsSpecialPaths() {
        for (String path : new String[]{"../outside", "Car\\..\\outside", "Car/./file",
                "Car/.. /file", "file:stream", "Car/*.mp4", "Car/file.", "Car/file "}) {
            try {
                SmbDestination.relative(path);
                fail("Accepted invalid SMB path: " + path);
            } catch (IllegalArgumentException expected) {
                // Invalid paths must not reach the share.
            }
        }
    }
}
