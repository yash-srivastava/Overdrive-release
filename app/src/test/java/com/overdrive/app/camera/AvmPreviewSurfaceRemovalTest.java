package com.overdrive.app.camera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** #1911: BYD100F removes the preview Surface before stopPreview + close; a missing method is fine. */
public class AvmPreviewSurfaceRemovalTest {

    /** Stand-in for the surface type. */
    static final class FakeSurface {
    }

    static final class IndexedCamera {
        final List<String> calls = new ArrayList<>();

        @SuppressWarnings("unused")
        private int rmPreviewSurface(FakeSurface s, int index) {
            calls.add("rm:" + index);
            return 0;
        }
    }

    static class RemoveNoIndexCamera {
        final List<String> calls = new ArrayList<>();

        @SuppressWarnings("unused")
        public void removePreviewSurface(FakeSurface s) {
            calls.add("remove");
        }
    }

    static final class SubCamera extends RemoveNoIndexCamera {
    }

    static final class NoRemovalCamera {
    }

    static final class ThrowingCamera {
        @SuppressWarnings("unused")
        public void rmPreviewSurface(FakeSurface s, int index) {
            throw new IllegalStateException("dead");
        }
    }

    @Test
    public void indexedRmPreviewSurfaceIsCalledWithTheIndex() {
        IndexedCamera cam = new IndexedCamera();
        assertEquals("removed(rc=0)",
                AvmPreviewSurfaceRemoval.remove(cam, FakeSurface.class, new FakeSurface(), 2));
        assertEquals("[rm:2]", cam.calls.toString());
    }

    @Test
    public void removePreviewSurfaceWithoutIndexAndInheritedMethodsAreFound() {
        SubCamera cam = new SubCamera();
        assertNotNull(AvmPreviewSurfaceRemoval.find(SubCamera.class, FakeSurface.class));
        assertEquals("removed",
                AvmPreviewSurfaceRemoval.remove(cam, FakeSurface.class, new FakeSurface(), 0));
        assertEquals("[remove]", cam.calls.toString());
    }

    @Test
    public void missingMethodOrFailureNeverThrows() {
        assertNull(AvmPreviewSurfaceRemoval.find(NoRemovalCamera.class, FakeSurface.class));
        assertEquals("unsupported", AvmPreviewSurfaceRemoval.remove(
                new NoRemovalCamera(), FakeSurface.class, new FakeSurface(), 0));
        assertEquals("failed(IllegalStateException)", AvmPreviewSurfaceRemoval.remove(
                new ThrowingCamera(), FakeSurface.class, new FakeSurface(), 0));
        assertEquals("unsupported",
                AvmPreviewSurfaceRemoval.remove(null, FakeSurface.class, new FakeSurface(), 0));
        assertEquals("unsupported",
                AvmPreviewSurfaceRemoval.remove(new IndexedCamera(), FakeSurface.class, null, 0));
    }

    /** The removal runs before the coordinator's stopPreview + close, and only on BYD100F. */
    @Test
    public void legacyCloseRemovesTheSurfaceBeforeStopAndClose() throws Exception {
        String gpu = new String(Files.readAllBytes(Paths.get(
                "src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java")),
                StandardCharsets.UTF_8);
        int remove = gpu.indexOf("removeLegacyPreviewSurfaceBeforeClose(cam);");
        int close = gpu.indexOf("return BydCameraCoordinator.closeCamera(cam, cameraSurfaceMode);");
        assertTrue(remove > 0 && close > remove);
        int helper = gpu.indexOf("private void removeLegacyPreviewSurfaceBeforeClose(Object cam)");
        assertTrue(gpu.indexOf("if (!byd100fRecovery || cam == null) return;", helper) > helper);
        int record = gpu.indexOf("recordLegacyPreviewSurface(cameraObj, cameraSurface, cameraSurfaceMode);");
        int add = gpu.indexOf("mAddSurface.invoke(cameraObj, cameraSurface, cameraSurfaceMode);");
        assertTrue(record > 0 && add > record);
    }
}
