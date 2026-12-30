package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.value.Label;
import com.overdrive.app.automation.value.StringValue;
import com.overdrive.app.automation.value.Value;
import com.overdrive.app.launcher.ClusterCast;

/**
 * Condition: whether an app is projected onto the driver cluster right now
 * ({@link ClusterCast#isActive()}: a "Move app to display → cluster" cast that "Stop cluster
 * cast" would take off). Value "on" or "off", read LIVE when the condition is evaluated, the
 * same way as {@link MediaSessionCondition}: {@code Automations.getStateValue} calls
 * {@link #liveValue} for this type, nothing is stored and there is no poller.
 * CONDITION-ONLY: starting or stopping a cast publishes no event.
 *
 * <p>Example: steering key Mode + cluster projection off → start the cast; steering key Mode +
 * cluster projection on → stop cluster cast. One key toggles the projection.
 */
public class ClusterProjectionCondition extends EventCondition {
    public static final String TYPE = "clusterProjection";

    public ClusterProjectionCondition() {
        super(new Label(TYPE, "automation.cluster_projection"),
                "automation.cluster_projection_description",
                new EnumType(new Label("state", "automation.state"),
                        new Label("on", "automation.on"),
                        new Label("off", "automation.off")));
    }

    @Override
    public boolean canTrigger() {
        return false;
    }

    /** "on" while a cluster cast is active, else "off"; null only when reading throws. */
    public static Value liveValue(EventData key) {
        try {
            // A cast and an upstream cluster layout (starting or running) both count as projecting.
            boolean on = ClusterCast.isActive()
                    || com.overdrive.app.launcher.ClusterLayouts.isActive()
                    || com.overdrive.app.launcher.ClusterLayouts.isBusy();
            return new StringValue(on ? "on" : "off");
        } catch (Throwable t) {
            return null;
        }
    }
}
