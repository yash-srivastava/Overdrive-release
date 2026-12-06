package com.overdrive.app.camera;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Stream;

/**
 * #1786: the app bundles android.hardware.IBYDCameraService/IBYDCameraUser under their framework names (kept
 * by R8). A constant-name Class.forName of such a class is rewritten by R8 into a direct reference plus a read of
 * a synthetic init field; on the car the framework's class wins and the read throws NoSuchFieldError.
 */
public class BundledFrameworkStubReflectionTest {

    @Test
    public void noConstantForNameOfABundledFrameworkStub() throws Exception {
        Path root = Paths.get("app/src/main/java");
        if (!Files.isDirectory(root)) root = Paths.get("../app/src/main/java");
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java")
                    || p.toString().endsWith(".kt"))::iterator) {
                String src = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
                assertFalse(f.toString(), src.contains("Class.forName(\"android.hardware.IBYDCameraService"));
                assertFalse(f.toString(), src.contains("Class.forName(\"android.hardware.IBYDCameraUser"));
            }
        }
    }

    @Test
    public void coordinatorSurvivesLinkageErrors() throws Exception {
        Path p = Paths.get("app/src/main/java/com/overdrive/app/camera/BydCameraCoordinator.java");
        if (!Files.exists(p)) p = Paths.get("..").resolve(p);
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        assertTrue(src.contains("Class<?> stubClass = IBYDCameraService.Stub.class;"));
        assertTrue(src.contains("} catch (ClassNotFoundException | NoClassDefFoundError e) {"));
        assertTrue(src.contains("logger.warn(\"IBYDCameraService setup failed: \" + e);"));
    }
}
