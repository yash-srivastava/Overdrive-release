package com.overdrive.app.daemon;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class CameraSystemLibraryPreloadTest {
    @Test public void missingLibraryDoesNotSkipLaterPreloads() {
        List<String> attempts = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        SystemLibraryPreloader.preload(library -> {
            attempts.add(library);
            if ("nativehelper".equals(library) || "cutils".equals(library)) {
                throw new UnsatisfiedLinkError("missing dependency");
            }
            if ("binder".equals(library)) throw new SecurityException("not accessible");
        }, (library, error) -> failures.add(library));

        assertEquals(Arrays.asList("nativehelper", "cutils", "utils", "binder", "gui", "bmmcamera"),
                attempts);
        assertEquals(Arrays.asList("cutils", "binder"), failures);
    }
}
