package com.overdrive.app.rails.bar;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * The bar resolves the platform methods it reflects on once per class: the table it searches is the
 * one getMethods() returns, in the same order, so the same method is picked as before.
 */
public class BarSystemReflectionCacheTest {

    @Test public void aClassMethodTableIsReadOnceAndMatchesGetMethods() {
        Method[] first = BarSystem.methodsOf(java.util.ArrayList.class);
        assertArrayEquals(java.util.ArrayList.class.getMethods(), first);
        assertSame(first, BarSystem.methodsOf(java.util.ArrayList.class));
        assertArrayEquals(String.class.getMethods(), BarSystem.methodsOf(String.class));
    }

    @Test public void theSettingsPathNoLongerCopiesMethodTablesPerCall() throws Exception {
        String source = read("app/src/main/java/com/overdrive/app/rails/bar/BarSystem.java");
        String settingsPath = body(source, "    static Object providerAcquire(")
                + body(source, "    static void providerRelease(")
                + body(source, "    private static Bundle providerCall(")
                + body(source, "    static Object activityManager()")
                + body(source, "    static int currentUser()");
        assertFalse(settingsPath.contains(".getMethods()"));
        assertFalse(settingsPath.contains("getField(\"provider\")"));
        assertFalse(settingsPath.contains(".getMethod(\"getService\").invoke"));
        assertTrue(settingsPath.contains("for (Method m : methodsOf(am.getClass())) {"));
        assertTrue(settingsPath.contains("for (Method m : methodsOf(provider.getClass())) {"));
    }

    private static String body(String source, String signature) {
        int start = source.indexOf(signature);
        assertTrue(signature, start >= 0);
        return source.substring(start, source.indexOf("\n    }\n", start));
    }

    private static String read(String relative) throws Exception {
        Path path = Paths.get(System.getProperty("user.dir"), relative);
        if (!Files.exists(path)) path = Paths.get(System.getProperty("user.dir")).getParent().resolve(relative);
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
