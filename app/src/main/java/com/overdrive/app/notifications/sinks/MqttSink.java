package com.overdrive.app.notifications.sinks;

import com.overdrive.app.daemon.CameraDaemon;
import com.overdrive.app.mqtt.MqttConnectionManager;
import com.overdrive.app.notifications.NotificationBus;
import com.overdrive.app.notifications.NotificationEvent;

/** Hands events to the MQTT connections that send them to Home Assistant, each on its own thread. */
public final class MqttSink implements NotificationBus.Sink {

    @Override
    public void onNotification(NotificationEvent event) {
        MqttConnectionManager mqtt = CameraDaemon.getMqttConnectionManager();
        if (mqtt != null) mqtt.publishEvent(event);
    }
}
