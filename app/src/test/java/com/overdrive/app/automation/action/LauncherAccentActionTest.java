package com.overdrive.app.automation.action;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.AutomationCategories;
import com.overdrive.app.automation.type.AccentType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.byd.light.LightConstants;
import com.overdrive.app.rails.host.LauncherAccent;
import com.overdrive.rails.accent.AccentContract;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/** lv2-ambientaccent: the "Launcher accent" action takes any of the launcher's accents, or matching the ambient light. */
public class LauncherAccentActionTest {

    private static AutomationAction parse(Action action, Object accent) throws Exception {
        JSONObject vars = new JSONObject();
        if (accent != null) vars.put("accent", accent);
        return action.fromJson(new JSONObject().put("variables", vars));
    }

    @Test
    public void theActionTakesOneAccentAndSitsWithTheDisplays() throws Exception {
        Action action = new Actions().getAction("launcherAccent");
        assertTrue(action instanceof LauncherAccentAction);
        List<Type> variables = ((LauncherAccentAction) action).getVariables();
        assertEquals(1, variables.size());
        assertTrue(variables.get(0) instanceof AccentType);
        assertEquals("accent", variables.get(0).getLabel().getId());
        assertEquals(AutomationCategories.DISPLAYS, AutomationCategories.forId("launcherAccent"));
    }

    @Test
    public void everyAccentTheLauncherKnowsIsAnArgument() throws Exception {
        Action action = new Actions().getAction("launcherAccent");
        for (String accent : new String[] {"ambient", "mint", "sky", "amber", "coral", "violet", "silver", "paint",
                "#CF39FF", "#fffe99", "#E9FEFF", "#00FFFF", "#0024E9"}) {
            AutomationAction parsed = parse(action, accent);
            assertNotNull(accent, parsed);
            assertEquals(accent, parsed.getVariables().get("accent"));
        }
    }

    @Test
    public void anythingElseIsRefusedAndAnOldRuleWithoutTheArgumentToo() throws Exception {
        Action action = new Actions().getAction("launcherAccent");
        for (Object bad : new Object[] {"pink", "", "#12345", "#1234567", "#GG0000", "CF39FF", "ambient light", 7,
                "#CF39FF#CF39FF"}) {
            assertNull(String.valueOf(bad), parse(action, bad));
        }
        // no accent at all: never a default (the first choice would quietly act)
        assertNull(parse(action, null));
    }

    @Test
    public void theEditorOffersTheNamedChoicesThenTheCarsColours() throws Exception {
        AccentType type = (AccentType) ((LauncherAccentAction) new Actions().getAction("launcherAccent")).getVariables().get(0);
        JSONObject json = type.toJson();
        assertEquals("accent", json.getString("type"));
        JSONArray options = json.getJSONArray("options");
        String[] ids = {"ambient", "mint", "sky", "amber", "coral", "violet", "silver", "paint"};
        assertEquals(ids.length, options.length());
        for (int i = 0; i < ids.length; i++) {
            JSONObject o = options.getJSONObject(i);
            assertEquals(ids[i], o.getString("id"));
            // the launcher's own colours carry their Customise swatch; the two "match" choices none
            assertEquals(o.getString("id"), !ids[i].equals("ambient") && !ids[i].equals("paint"), o.has("swatch"));
        }
        // before the rails have read the car's palette: BYD's 31
        JSONArray colours = json.getJSONArray("colourCodes");
        assertEquals(LightConstants.AMBIENT_COLOURS.length, colours.length());
        assertEquals("#FFFE99", colours.getString(16));
    }

    @Test
    public void theContractReadsAccentsAsTheLauncherDoes() {
        assertEquals("ambient", AccentContract.normalise(" Ambient "));
        assertEquals("sky", AccentContract.normalise("SKY"));
        assertEquals("#CF39FF", AccentContract.normalise("#cf39ff"));
        assertNull(AccentContract.normalise("blue"));
        assertNull(AccentContract.normalise(null));
        assertEquals(0xFFCF39FF, AccentContract.colourOf("#cf39ff"));
        assertEquals(0, AccentContract.colourOf("coral"));
        assertEquals("#00FFFF", AccentContract.colour(0xFF00FFFF));
        assertTrue(AccentContract.valid("paint"));
        assertFalse(AccentContract.valid("colour"));
    }

    @Test
    public void theLaunchersAnswerReadsPlainly() {
        LauncherAccent.Result set = LauncherAccent.set("not-an-accent");
        assertEquals(LauncherAccent.Outcome.INVALID, set.outcome);
        assertFalse(set.ok());
        assertTrue(set.message, set.message.contains("not a launcher accent"));
    }

    @Test
    public void englishLabelsExist() throws Exception {
        JSONObject server = new JSONObject(read("app/src/main/assets/server-i18n/en.json")).getJSONObject("automation");
        for (String key : new String[] {"launcher_accent", "launcher_accent_description", "launcher_accent_colour",
                "launcher_accent_ambient", "launcher_accent_mint", "launcher_accent_sky", "launcher_accent_amber",
                "launcher_accent_coral", "launcher_accent_violet", "launcher_accent_silver", "launcher_accent_paint",
                "launcher_accent_car_colours"}) {
            assertTrue("Missing automation." + key, server.has(key));
        }
    }

    @Test
    public void theWebEditorDrawsTheAccentPicker() throws Exception {
        String script = read("app/src/main/assets/web/shared/automations.js");
        assertTrue(script.contains("case 'accent': return this.createAccentInput(data, defaultValue, eventListener);"));
        String page = read("app/src/main/assets/web/local/automations.html");
        assertTrue(page.contains("automations.js?v=av82"));
        assertTrue(page.contains("automations.css?v=av58"));
    }

    private static String read(String relativePath) throws Exception {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++, current = current.getParent()) {
            Path candidate = current.resolve(relativePath);
            if (Files.isRegularFile(candidate)) {
                return new String(Files.readAllBytes(candidate), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Missing " + relativePath);
    }
}
