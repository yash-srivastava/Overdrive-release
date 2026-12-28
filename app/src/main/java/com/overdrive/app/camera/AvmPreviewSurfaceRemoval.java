package com.overdrive.app.camera;

import java.lang.reflect.Method;

/**
 * BYD100F (#1911): remove the preview Surface from an AVMCamera before {@code stopPreview()} and
 * {@code close()}, the order field analysis found in parked sentry that runs on these cars without
 * a time limit. The legacy path (addPreviewSurface + startPreview) used to go straight to
 * stopPreview + close with the Surface still attached.
 *
 * <p>Firmware names the call {@code rmPreviewSurface} (as the SurfaceTexture mode already uses) or
 * {@code removePreviewSurface}, with or without the preview index. A missing method or a failing
 * call is never fatal: the caller always goes on to stopPreview + close.
 */
final class AvmPreviewSurfaceRemoval {

    static final String[] METHOD_NAMES = {"rmPreviewSurface", "removePreviewSurface"};

    private AvmPreviewSurfaceRemoval() {
    }

    /** The removal method on {@code cameraClass} for {@code surfaceType}, or null when none. */
    static Method find(Class<?> cameraClass, Class<?> surfaceType) {
        if (cameraClass == null || surfaceType == null) return null;
        for (String name : METHOD_NAMES) {
            Method m = lookup(cameraClass, name, surfaceType, int.class);
            if (m != null) return m;
            m = lookup(cameraClass, name, surfaceType);
            if (m != null) return m;
        }
        return null;
    }

    /**
     * Removes {@code surface} from {@code camera}. Returns the outcome for the log: "removed",
     * "unsupported" or "failed(...)"; never throws.
     */
    static String remove(Object camera, Class<?> surfaceType, Object surface, int index) {
        if (camera == null || surface == null) return "unsupported";
        try {
            Method m = find(camera.getClass(), surfaceType);
            if (m == null) return "unsupported";
            Object rc = m.getParameterTypes().length == 2
                    ? m.invoke(camera, surface, index)
                    : m.invoke(camera, surface);
            return m.getReturnType() == void.class ? "removed" : "removed(rc=" + rc + ")";
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException
                    && t.getCause() != null ? t.getCause() : t;
            return "failed(" + cause.getClass().getSimpleName() + ")";
        }
    }

    private static Method lookup(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // Try the superclass.
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }
}
