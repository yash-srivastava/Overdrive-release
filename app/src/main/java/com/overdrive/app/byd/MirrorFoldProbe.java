package com.overdrive.app.byd;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.regex.Pattern;

/**
 * Whether the mirrors are folded has no verified read on these cars, so core reports it unknown and the launcher's
 * car picture keeps its mirrors still. This debug-only, read-only probe lists the candidate reads so the real one can
 * be found on a car: run it with the mirrors folded, then unfolded, and see which value follows them.
 *
 * <p>{@code GET /api/debug/seat/read?group=mirror} on a debug build: the candidate feature ids on the bodywork, setting
 * and rear-view-mirror devices, every no-argument mirror or fold getter those devices have (name and value), and on
 * DiLink 5 the body and setting adapters' mirror reads. Nothing is written and nothing moves.
 */
public final class MirrorFoldProbe {
    private MirrorFoldProbe() {}

    private static final Pattern NAME = Pattern.compile("(?i)mirror|fold");

    /** The candidate state ids: the mirror device's state, the auto-fold capability and the fold commands' own ids. */
    static BodyworkSeatProbe.Id[] ids() {
        return new BodyworkSeatProbe.Id[]{
            new BodyworkSeatProbe.Id("REAR_VIEW_MIRROR_STATE", BydFeatureIds.MIRROR_REARVIEW_STATE),
            new BodyworkSeatProbe.Id("HAVE_REARVIEW_MIRROR_AUTO_FOLD", BydFeatureIds.MIRROR_HAVE_AUTO_FOLD),
            new BodyworkSeatProbe.Id("BODYWORK_REARVIEW_MIRROR_SET", BydFeatureIds.MIRROR_REARVIEW_SET),
            new BodyworkSeatProbe.Id("SET_OUTSIDE_REARVIEW_MIRROR_FOLD_SET", BydFeatureIds.SETTING_OUTSIDE_REARVIEW_MIRROR_FOLD_SET),
        };
    }

    static String[] devices() {
        String[] mirror = BodyworkSeatProbe.MIRROR_DEVICE_CANDIDATES;
        String[] out = new String[mirror.length + 2];
        out[0] = BodyworkSeatProbe.BODYWORK_DEVICE;
        out[1] = BydConstants.MIRROR_FOLD_SETTING_DEVICE_CLASS;
        System.arraycopy(mirror, 0, out, 2, mirror.length);
        return out;
    }

    public static JSONObject probe(Context ctx) {
        JSONObject r = new JSONObject();
        try {
            r.put("how", "read with the mirrors folded, then unfolded: a value that follows them is the fold state");
            JSONArray byId = new JSONArray();
            for (String device : devices()) byId.put(BodyworkSeatProbe.readIdsOnDevice(ctx, device, ids()));
            r.put("ids", byId);
            JSONArray getters = new JSONArray();
            Context permissive = new BodyworkSeatProbe.PermissiveContext(ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx);
            for (String device : devices()) getters.put(getters(device, permissive));
            r.put("getters", getters);
            if (com.overdrive.app.camera.dilink5.DiLink5Platform.isSelected()) {
                r.put("dilink5", BodyworkSeatProbe.probeDiLink5Adapters(ctx));
            }
        } catch (Throwable t) {
            try { r.put("exception", String.valueOf(t)); } catch (Exception ignored) {}
        }
        return r;
    }

    /** Every public no-argument getter of [deviceClass] whose name says mirror or fold, with what it returns now. */
    private static JSONObject getters(String deviceClass, Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("deviceClass", deviceClass);
            Object device = BydDeviceHelper.getDevice(deviceClass, ctx);
            if (device == null) { o.put("error", "not present on this firmware"); return o; }
            JSONArray list = new JSONArray();
            for (Method m : device.getClass().getMethods()) {
                String n = m.getName();
                if (!NAME.matcher(n).find() || m.getParameterTypes().length != 0 || Modifier.isStatic(m.getModifiers())) continue;
                if (!(n.startsWith("get") || n.startsWith("is") || n.startsWith("has"))) continue;
                Class<?> t = m.getReturnType();
                if (!(t.isPrimitive() || t == String.class || t.isArray()) || t == void.class) continue;
                JSONObject g = new JSONObject().put("name", n);
                try {
                    Object v = m.invoke(device);
                    g.put("value", v != null && v.getClass().isArray() ? arrayText(v) : String.valueOf(v));
                } catch (Throwable e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    g.put("error", c.getClass().getSimpleName() + ": " + c.getMessage());
                }
                list.put(g);
            }
            o.put("getters", list);
        } catch (Throwable t) {
            try { o.put("exception", String.valueOf(t)); } catch (Exception ignored) {}
        }
        return o;
    }

    private static String arrayText(Object a) {
        StringBuilder s = new StringBuilder("[");
        int n = java.lang.reflect.Array.getLength(a);
        for (int i = 0; i < n && i < 32; i++) { if (i > 0) s.append(','); s.append(java.lang.reflect.Array.get(a, i)); }
        return s.append(n > 32 ? ",...]" : "]").toString();
    }
}
