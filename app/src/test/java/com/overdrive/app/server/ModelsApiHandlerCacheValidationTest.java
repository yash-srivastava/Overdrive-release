package com.overdrive.app.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;

/** Ensures APK/manifest updates cannot keep serving an old same-named GLB. */
public class ModelsApiHandlerCacheValidationTest {

    @Test
    public void cachedModelMustMatchManifestSizeAndSha256() throws Exception {
        Path model = Files.createTempFile("overdrive-model-cache", ".glb");
        try {
            byte[] bytes = "verified-model-v12".getBytes(StandardCharsets.UTF_8);
            Files.write(model, bytes);
            String sha = hex(MessageDigest.getInstance("SHA-256").digest(bytes));

            assertTrue(ModelsApiHandler.cacheMatchesManifest(
                    model.toFile(), bytes.length, sha));
            assertTrue(ModelsApiHandler.cacheMatchesManifest(
                    model.toFile(), bytes.length, ""));
            assertFalse(ModelsApiHandler.cacheMatchesManifest(
                    model.toFile(), bytes.length + 1L, sha));
            assertFalse(ModelsApiHandler.cacheMatchesManifest(
                    model.toFile(), bytes.length,
                    "0000000000000000000000000000000000000000000000000000000000000000"));
        } finally {
            Files.deleteIfExists(model);
        }
    }

    @Test
    public void everyBundledModelMatchesItsManifestMetadata() throws Exception {
        Path manifestPath = repositoryPath(
                "app/src/main/assets/web/shared/models/manifest.json");
        JSONObject manifest = new JSONObject(new String(
                Files.readAllBytes(manifestPath), StandardCharsets.UTF_8));
        JSONArray models = manifest.getJSONArray("models");

        for (int i = 0; i < models.length(); i++) {
            JSONObject entry = models.getJSONObject(i);
            if (!entry.optBoolean("bundled", false)) continue;

            Path model = manifestPath.getParent().resolve(entry.getString("file"));
            assertTrue("Missing bundled model: " + model, Files.isRegularFile(model));
            assertTrue(entry.getString("id"),
                    ModelsApiHandler.cacheMatchesManifest(
                            model.toFile(),
                            entry.getLong("sizeBytes"),
                            entry.getString("sha256")));
        }
    }

    @Test
    public void atto2PickerTrimsHaveTheirOwnPacksAndReuseOneMesh() throws Exception {
        Path path = repositoryPath("app/src/main/assets/web/shared/models/manifest.json");
        JSONObject manifest = new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
        JSONArray models = manifest.getJSONArray("models");
        JSONObject ev = model(models, "atto2");
        assertEquals(45.1, ev.getDouble("nominalKwh"), 0.0);
        assertFalse(ev.optBoolean("phev"));

        JSONObject active = model(models, "atto2-dmi-7-8");
        JSONObject boost = model(models, "atto2-dmi-18");
        assertEquals("BYD ATTO 2 DM-i Active (7.8 kWh)", active.getString("name"));
        assertEquals("BYD ATTO 2 DM-i Boost (18.0 kWh)", boost.getString("name"));
        assertEquals(7.8, active.getDouble("nominalKwh"), 0.0);
        assertEquals(18.0, boost.getDouble("nominalKwh"), 0.0);
        for (JSONObject trim : new JSONObject[]{active, boost}) {
            assertTrue(trim.getBoolean("phev"));
            for (String field : new String[]{"file", "sizeBytes", "sha256", "bundled",
                    "forwardAxis", "paintMeshHint"}) {
                assertEquals(field, ev.get(field), trim.get(field));
            }
        }

        assertTrue(ModelsApiHandler.changesExplicitTrim(manifest, "atto2", "atto2-dmi-7-8"));
        assertTrue(ModelsApiHandler.changesExplicitTrim(manifest, "atto2-dmi-18", "atto2-dmi-7-8"));
        assertTrue(ModelsApiHandler.changesExplicitTrim(manifest, "atto2-dmi-7-8", "atto2"));
        assertFalse(ModelsApiHandler.changesExplicitTrim(manifest, "atto2-dmi-7-8", "atto2-dmi-7-8"));
        assertFalse(ModelsApiHandler.changesExplicitTrim(manifest, "atto2", "seal"));
    }

    private static JSONObject model(JSONArray models, String id) throws org.json.JSONException {
        for (int i = 0; i < models.length(); i++) {
            JSONObject entry = models.getJSONObject(i);
            if (id.equals(entry.getString("id"))) return entry;
        }
        throw new AssertionError("Missing vehicle choice " + id);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format("%02x", value));
        }
        return result.toString();
    }

    private static Path repositoryPath(String relativePath) {
        Path current = Paths.get(System.getProperty("user.dir"))
                .toAbsolutePath()
                .normalize();
        while (current != null) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) return candidate;

            Path fromModule = current.resolve(relativePath.replaceFirst("^app/", ""));
            if (Files.isRegularFile(fromModule)) return fromModule;
            current = current.getParent();
        }
        throw new AssertionError("Could not locate repository file: " + relativePath);
    }
}
