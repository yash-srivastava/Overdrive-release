package com.overdrive.app.automation.action;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.FeatureActions;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * Does something a feature offers ({@link FeatureActions}). It always parses, so an automation that uses it is kept
 * while its feature is away; the editor lists it only while a feature offers something.
 */
public class FeatureAction extends DeclaredAction {
    static final String TYPE = "feature";

    public FeatureAction() {
        super(TYPE, new Label(TYPE, "automation.feature_action"), "automation.feature_action_description",
                List.of(new EnumType(new Label("action", "automation.action")) {
                    @Override
                    public boolean isValidValue(String value) {
                        return FeatureActions.isValid(value);
                    }

                    @Override
                    protected void appendSchemaFields(JSONObject json) throws JSONException {
                        json.put("options", FeatureActions.options());
                    }
                }));
    }

    @Override
    public void trigger(AutomationAction automationAction) {
        triggerWithResult(automationAction);
    }

    @Override
    public boolean triggerWithResult(AutomationAction automationAction) {
        Object action = automationAction.getVariables().get("action");
        return FeatureActions.run(action == null ? null : action.toString());
    }
}
