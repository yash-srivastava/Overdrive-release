package com.overdrive.app.mcp.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.mcp.McpArgs;
import com.overdrive.app.mcp.McpScope;
import com.overdrive.app.mcp.McpTool;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Tool metadata, schemas and argument checks: everything that runs before the camera code. */
public class CameraToolsArgsTest {

    @Test
    public void bothToolsAreReadOnlyCameraBucketTools() {
        List<McpTool> tools = CameraTools.all();
        assertEquals(2, tools.size());
        assertEquals("get_camera_snapshot", tools.get(0).name());
        assertEquals("get_event_snapshot", tools.get(1).name());
        for (McpTool t : tools) {
            assertTrue(t.name(), t.name().matches("^[a-z][a-z0-9_]{2,47}$"));
            assertEquals(t.name(), McpScope.READ, t.scope());
            assertEquals(t.name(), "camera", t.rateBucket());
            assertTrue(t.name(), t.readOnly());
            assertFalse(t.name(), t.destructive());
            assertTrue(t.name(), t.idempotent());
            assertFalse(t.name(), t.title().isEmpty());
        }
    }

    @Test
    public void cameraSchemaIsAClosedEnumOfFiveCameras() throws Exception {
        JSONObject schema = tool("get_camera_snapshot").inputSchema();
        assertEquals("object", schema.getString("type"));
        assertFalse(schema.getBoolean("additionalProperties"));
        assertEquals("camera", schema.getJSONArray("required").getString(0));
        JSONObject camera = schema.getJSONObject("properties").getJSONObject("camera");
        assertEquals("string", camera.getString("type"));
        JSONArray values = camera.getJSONArray("enum");
        assertEquals(5, values.length());
        String[] expected = {"front", "rear", "left", "right", "all"};
        for (int i = 0; i < expected.length; i++) assertEquals(expected[i], values.getString(i));
    }

    @Test
    public void eventSchemaTakesOneIndexIdByPattern() throws Exception {
        JSONObject schema = tool("get_event_snapshot").inputSchema();
        assertFalse(schema.getBoolean("additionalProperties"));
        assertEquals("event_id", schema.getJSONArray("required").getString(0));
        JSONObject id = schema.getJSONObject("properties").getJSONObject("event_id");
        assertEquals("string", id.getString("type"));
        assertEquals(32, id.getInt("maxLength"));
        assertEquals("^[0-9a-fA-F]{32}$", id.getString("pattern"));
        assertEquals(1, schema.getJSONObject("properties").length());

        String runtime = runtimeId();
        assertTrue(runtime.matches(id.getString("pattern")));
        assertTrue(runtime.toUpperCase(Locale.ROOT).matches(id.getString("pattern")));
        assertFalse(runtime.substring(1).matches(id.getString("pattern")));
        assertFalse(("g" + runtime.substring(1)).matches(id.getString("pattern")));
        assertFalse(("../" + runtime).matches(id.getString("pattern")));
    }

    @Test
    public void descriptionsTellTheModelWhatItGets() {
        String camera = tool("get_camera_snapshot").description();
        assertTrue(camera.contains("capturedAt"));
        assertTrue(camera.contains("always tell the user when the frame was taken"));
        assertTrue(camera.contains("busy with retryAfterSec"));
        assertTrue(camera.contains("at most once every 2 minutes"));
        assertTrue(camera.contains("car_asleep when the battery is too low"));
        assertTrue(camera.contains("clockUnset"));
        assertTrue(camera.contains("On DiLink 5 cars stills work only while the car is on or Sentry/recording"));
        assertTrue(camera.contains("event_clip"));
        assertTrue(camera.contains("No live stream"));
        String event = tool("get_event_snapshot").description();
        assertTrue(event.contains("list_sentry_events"));
        assertTrue(event.contains("time and kind"));
        assertTrue(event.contains("not_found"));
    }

    @Test
    public void cameraArgumentAcceptsTheFiveCamerasInAnyCase() throws Exception {
        for (String c : new String[] {"front", "rear", "left", "right", "all"}) {
            assertEquals(c, CameraTools.cameraArg(new JSONObject().put("camera", c)));
            assertEquals(c, CameraTools.cameraArg(new JSONObject().put("camera", c.toUpperCase(Locale.ROOT))));
        }
        assertEquals("rear", CameraTools.cameraArg(new JSONObject().put("camera", "  Rear ")));
    }

    @Test
    public void cameraArgumentRefusesAnythingElse() throws Exception {
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject()));
        assertInvalid(() -> CameraTools.cameraArg(null));
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject().put("camera", "cabin")));
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject().put("camera", "windshield")));
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject().put("camera", "")));
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject().put("camera", 1)));
        assertInvalid(() -> CameraTools.cameraArg(new JSONObject().put("camera", "front").put("quality", 100)));
        McpArgs.Invalid e = assertThrows(McpArgs.Invalid.class,
                () -> CameraTools.cameraArg(new JSONObject().put("camera", "top")));
        assertTrue(e.getMessage(), e.getMessage().contains("front"));
    }

    @Test
    public void toolCallValidatesBeforeTouchingTheCar() {
        McpTool camera = tool("get_camera_snapshot");
        McpTool event = tool("get_event_snapshot");
        assertThrows(McpArgs.Invalid.class, () -> camera.call(new JSONObject().put("camera", "inside"), null));
        assertThrows(McpArgs.Invalid.class, () -> event.call(new JSONObject().put("event_id", "../x"), null));
    }

    @Test
    public void eventIdIsAnIndexIdLowerCased() throws Exception {
        String id = runtimeId();
        assertEquals(id, CameraTools.eventIdArg(new JSONObject().put("event_id", id)));
        assertEquals(id, CameraTools.eventIdArg(
                new JSONObject().put("event_id", id.toUpperCase(Locale.ROOT))));
        assertTrue(CameraTools.isEventId(id));
    }

    @Test
    public void eventIdRefusesPathsAndOtherShapes() throws Exception {
        String id = runtimeId();
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject()));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", id.substring(1))));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", id + "0")));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", "g" + id.substring(1))));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", "../" + id)));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", id.substring(0, 31) + "/")));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", "event_20261219_101010.mp4")));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", 42)));
        assertInvalid(() -> CameraTools.eventIdArg(new JSONObject().put("event_id", id).put("camera", "all")));
        assertFalse(CameraTools.isEventId(null));
        assertFalse(CameraTools.isEventId(""));
    }

    private static McpTool tool(String name) {
        for (McpTool t : CameraTools.all()) {
            if (t.name().equals(name)) return t;
        }
        throw new AssertionError("missing tool " + name);
    }

    /** A recordings-index-shaped id made at run time (32 lower-case hex digits). */
    private static String runtimeId() {
        String id = UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
        assertEquals(32, id.length());
        return id;
    }

    private static void assertInvalid(org.junit.function.ThrowingRunnable call) {
        McpArgs.Invalid e = assertThrows(McpArgs.Invalid.class, call);
        assertNotNull(e.getMessage());
    }
}
