package com.overdrive.app.automation.condition;

import com.overdrive.app.automation.Automations;
import com.overdrive.app.automation.type.EnumType;
import com.overdrive.app.automation.type.SavedSeatPositionType;
import com.overdrive.app.automation.type.Type;
import com.overdrive.app.automation.value.Label;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Trigger: a saved seat position was applied by the driver, from the positions page or a widget.
 * An apply made by an automation run does not fire it, so a rule that applies a position (or two
 * rules applying each other's) cannot re-trigger itself. Variable {@code position}: the position's
 * id, as the apply action stores it, or
 * {@link SavedSeatPositionType#ANY} for any position (one rule for every driver).
 *
 * <p>Fires on every apply that passes the pre-flight checks, also when the car refuses to move
 * the seat (gear, car off): the driver chose the position, which is what a rule such as "switch
 * the app profile for this driver" reacts to.
 *
 * <p>Trigger-only. Each apply publishes a new sequence number for its position, so applying the
 * same position twice fires twice; the number means nothing and is never compared.
 */
public class SeatPositionAppliedTrigger extends EventCondition {
    public static final String TYPE = "seatPositionApplied";
    public static final String POSITION = "position";

    private static final SavedSeatPositionType POSITION_TYPE =
            new SavedSeatPositionType(new Label(POSITION, "automation.seat_position_applied_position"), true);
    private static final AtomicLong SEQ = new AtomicLong();

    public SeatPositionAppliedTrigger() {
        super(new Label(TYPE, "automation.seat_position_applied"),
                "automation.seat_position_applied_description",
                // Never compared (trigger-only); a single state documents it.
                new EnumType(new Label("state", "automation.state"),
                        new Label("applied", "automation.seat_position_applied_state")));
    }

    /** The trigger key for a position id. Matched by EventData equality. */
    public static EventData event(String positionId) {
        Map<String, String> v = new HashMap<>();
        v.put(POSITION, positionId);
        return new EventData(TYPE, v);
    }

    /** Called when a position is applied. Ignored inside an automation run (no loops). */
    public static void publish(String positionId) {
        if (positionId == null || !POSITION_TYPE.isValidValue(positionId)
                || SavedSeatPositionType.ANY.equals(positionId)) return;
        if (Automations.currentExecutionToken() != null) return;
        String seq = Long.toString(SEQ.incrementAndGet());
        Automations.updateObservedEdge(event(positionId), seq);
        Automations.updateObservedEdge(event(SavedSeatPositionType.ANY), seq);
    }

    @Override
    public EventData eventData(JSONObject input) {
        JSONObject vars = input == null ? null : input.optJSONObject("variables");
        if (vars == null) return null;
        String id = vars.optString(POSITION, "").trim();
        return POSITION_TYPE.isValidValue(id) ? event(id) : null;
    }

    @Override
    protected List<? extends Type> schemaVariables() {
        return List.of(POSITION_TYPE);
    }

    @Override
    protected String mqttSchemaKey() {
        return null;
    }

    @Override
    public boolean canCondition() {
        return false;
    }
}
