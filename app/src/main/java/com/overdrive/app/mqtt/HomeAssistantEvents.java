package com.overdrive.app.mqtt;

import com.overdrive.app.notifications.NotificationEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** OverDrive's notifications as Home Assistant event entities, one per group of categories. */
public final class HomeAssistantEvents {

    static final class Group {
        final String key, name, icon;
        /** Notification categories, sent as the event type. Home Assistant refuses a type it wasn't told about. */
        final List<String> types;

        private Group(String key, String name, String icon, String... types) {
            this.key = key; this.name = name; this.icon = icon;
            this.types = Collections.unmodifiableList(Arrays.asList(types));
        }

        String topic(String baseTopic) { return baseTopic + "/event/" + key; }
    }

    static final List<Group> GROUPS = Collections.unmodifiableList(Arrays.asList(
            new Group("sentry", "Sentry Event", "mdi:shield-car",
                    "surveillance.motion", "surveillance.motion.notice", "surveillance.motion.alert",
                    "surveillance.motion.critical", "surveillance.proximity", "surveillance.impact"),
            new Group("charging", "Charging Event", "mdi:ev-station",
                    "vehicle.charging.started", "vehicle.charging.stopped", "vehicle.charging.full",
                    "vehicle.charging.fault", "vehicle.camp.battery_low"),
            new Group("security", "Security Event", "mdi:shield-lock",
                    "vehicle.security.door.opened", "vehicle.security.door.closed",
                    "vehicle.security.login.success", "vehicle.security.login.failed",
                    "remote_agent", "service_visit"),
            new Group("health", "Vehicle Health Event", "mdi:car-wrench",
                    "vehicle.health.tyre.pressure", "vehicle.health.tyre.leak", "vehicle.health.battery",
                    "vehicle.health.soh.frame_mismatch", "vehicle.maintenance.due"),
            new Group("system", "System Event", "mdi:bell",
                    "storage.write.error", "network.hotspot.limit", "automation.action", "genai.insight",
                    "parking.session.started", "parking.session.ended",
                    "driving_alerts", "driving_alerts_critical")));

    private HomeAssistantEvents() {}

    /**
     * The group an event is sent in, or null when it isn't sent. Proximity lock and unlock results
     * (vehicle.security.remote_access) are in no group: they need their own consent per channel.
     */
    static Group groupOf(NotificationEvent event) {
        if (event.isPushSuppressed() || event.data.optBoolean("test")) return null;
        for (Group group : GROUPS) {
            if (group.types.contains(event.category)) return group;
        }
        return null;
    }

    /** Only these fields: the body and data can hold coordinates or sign-in addresses. */
    static String payload(NotificationEvent event) throws JSONException {
        JSONObject payload = new JSONObject()
                .put("event_type", event.category)
                .put("severity", event.severity.name().toLowerCase(Locale.ROOT))
                .put("title", event.title)
                .put("time", Instant.ofEpochMilli(event.timestamp).toString());
        if ("vehicle.charging.stopped".equals(event.category)) {
            payload.put("reason", event.data.optString("reason", "unknown"));
        }
        return payload.toString();
    }

    static void addComponents(JSONObject components, String node, String baseTopic) throws JSONException {
        for (Group group : GROUPS) {
            components.put("event_" + group.key, new JSONObject()
                    .put("p", "event")
                    .put("name", group.name)
                    .put("unique_id", node + "_event_" + group.key)
                    .put("state_topic", group.topic(baseTopic))
                    .put("event_types", new JSONArray(group.types))
                    .put("icon", group.icon));
        }
    }
}
