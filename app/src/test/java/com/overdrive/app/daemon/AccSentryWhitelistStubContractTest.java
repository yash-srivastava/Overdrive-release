package com.overdrive.app.daemon;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AccSentryWhitelistStubContractTest {
    @Test public void whitelistReflectsFrameworkStubAndRetainsDirectFallback() throws Exception {
        String rel = "app/src/main/java/com/overdrive/app/daemon/AccSentryDaemon.java";
        File f = new File(rel).exists() ? new File(rel) : new File("..", rel);
        String source = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        int start = source.indexOf("private static boolean whitelistAccPackage(String pkg)");
        int end = source.indexOf("private static boolean whitelistViaDirectTransact", start);
        assertTrue(start >= 0 && end > start);
        String method = source.substring(start, end);
        assertTrue(method.contains("String descriptor = binder.getInterfaceDescriptor();"));
        assertTrue(method.contains("!\"android.os.IAccModeManager\".equals(descriptor)"));
        assertTrue(method.contains("descriptor + \"$Stub\", false, IBinder.class.getClassLoader()"));
        assertFalse(method.contains("Class.forName(\"android.os.IAccModeManager$Stub\")"));
        assertTrue(method.contains("success = whitelistViaDirectTransact(binder, pkg);"));
    }
}
