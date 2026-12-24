package com.overdrive.app.daemon;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Best-effort preload of firmware-dependent system libraries. */
final class SystemLibraryPreloader {
    private SystemLibraryPreloader() {}

    static void preload(Consumer<String> load, BiConsumer<String, Throwable> onFailure) {
        for (String library : new String[]{"nativehelper", "cutils", "utils", "binder", "gui", "bmmcamera"}) {
            try {
                load.accept(library);
            } catch (LinkageError | SecurityException e) {
                // nativehelper has always been optional on these firmware builds.
                if (!"nativehelper".equals(library)) onFailure.accept(library, e);
            }
        }
    }
}
