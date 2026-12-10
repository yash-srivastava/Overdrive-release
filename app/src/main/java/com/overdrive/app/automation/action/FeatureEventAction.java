package com.overdrive.app.automation.action;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.FeatureAutomations;
import com.overdrive.app.automation.type.StringType;
import com.overdrive.app.automation.value.Label;

import java.util.List;

/**
 * Tells the feature that owns the running automation that it fired ({@link FeatureAutomations.Callback}), with an
 * event name. Hidden from the owner's action catalog, and refused in any automation a feature doesn't own.
 */
public class FeatureEventAction extends DeclaredAction {
    static final String TYPE = "featureEvent";

    public FeatureEventAction() {
        super(TYPE, new Label(TYPE, "automation.feature_event"), "automation.feature_event_description",
                List.of(new StringType(new Label("event", "automation.feature_event_name"), 64)));
    }

    @Override
    public void trigger(AutomationAction automationAction) {
        Object raw = automationAction.getVariables().get("event");
        FeatureAutomations.fire(Automations.currentExecutionAutomationId(), raw == null ? "" : raw.toString());
    }
}
