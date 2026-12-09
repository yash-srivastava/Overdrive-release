package com.overdrive.app.automation.type;

import com.overdrive.app.automation.value.Label;
import com.overdrive.app.server.Messages;
import com.overdrive.rails.accent.AccentContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Supplier;

/**
 * lv2-ambientaccent: the OverDrive Launcher's accent, as AccentContract names it: match the ambient light, one of the
 * launcher's colours, the car's paint, or a {@code #RRGGBB} colour (the editor offers the car's ambient colours). The
 * editor draws it as swatches: {@code options} carry each named choice's swatch, {@code colourCodes} the car's colours.
 */
public class AccentType extends StringSchemaType {
    private static final String TYPE = "accent";

    /** The named choices in the editor's order, with the launcher's Customise swatches (none for ambient and paint). */
    private static final String[][] CHOICES = {
            {AccentContract.AMBIENT, "automation.launcher_accent_ambient", ""},
            {AccentContract.MINT, "automation.launcher_accent_mint", "#5DDBB6"},
            {AccentContract.SKY, "automation.launcher_accent_sky", "#58B9FF"},
            {AccentContract.AMBER, "automation.launcher_accent_amber", "#F6C343"},
            {AccentContract.CORAL, "automation.launcher_accent_coral", "#FF8A6B"},
            {AccentContract.VIOLET, "automation.launcher_accent_violet", "#C58CFF"},
            {AccentContract.SILVER, "automation.launcher_accent_silver", "#EFEFEF"},
            {AccentContract.PAINT, "automation.launcher_accent_paint", ""},
    };

    private final Supplier<String[]> carColours;

    /** @param carColours the car's ambient colours as {@code #RRGGBB}, read each time the schema is sent */
    public AccentType(Label label, Supplier<String[]> carColours) {
        super(label, TYPE);
        this.carColours = carColours;
    }

    @Override
    public boolean isValidValue(String value) {
        return value != null && value.length() <= 16 && AccentContract.valid(value);
    }

    @Override
    protected void appendSchemaFields(JSONObject json) throws JSONException {
        JSONArray options = new JSONArray();
        for (String[] c : CHOICES) {
            JSONObject o = new Label(c[0], c[1]).toJson();
            if (!c[2].isEmpty()) o.put("swatch", c[2]);
            options.put(o);
        }
        json.put("options", options);
        String[] colours = carColours.get();
        json.put("colourCodes", new JSONArray(colours != null ? java.util.Arrays.asList(colours)
                : java.util.Collections.emptyList()));
        json.put("coloursLabel", Messages.get("automation.launcher_accent_car_colours"));
    }
}
