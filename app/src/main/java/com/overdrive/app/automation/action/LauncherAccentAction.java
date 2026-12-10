package com.overdrive.app.automation.action;

import com.overdrive.app.automation.AutomationAction;
import com.overdrive.app.automation.type.AccentType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.rails.host.LauncherAccent;

import java.util.List;

/**
 * lv2-ambientaccent: sets the OverDrive Launcher's accent (AccentType), or has it match the car's ambient light again.
 * In-process, like {@link RadioAction}: core calls the launcher's own provider (which starts the launcher when it isn't
 * running), so the launcher saves the accent as a pick in Customise would. A launcher that isn't installed, is turned
 * off or is too old to take it fails the step, with the reason in the daemon log.
 */
public class LauncherAccentAction extends DeclaredAction {
    private static final String TYPE = "launcherAccent";

    public LauncherAccentAction(Label label, String description) {
        super(TYPE, label, description, List.of(
                new AccentType(new Label("accent", "automation.launcher_accent_colour"), LauncherAccent::carColours)));
    }

    @Override
    public void trigger(AutomationAction automationAction) {
        triggerWithResult(automationAction);
    }

    @Override
    public boolean triggerWithResult(AutomationAction automationAction) {
        Object accent = automationAction.getVariables().get("accent");
        LauncherAccent.Result r = LauncherAccent.set(accent == null ? null : accent.toString());
        if (r.ok()) {
            logger.info("Automation launcherAccent: " + r.message);
        } else {
            logger.warn("Automation launcherAccent: " + r.message);
        }
        return r.ok();
    }
}
