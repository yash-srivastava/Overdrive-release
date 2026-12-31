package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Properties;

public class MqttAccessTokenTest {

    private static MqttConnectionConfig config(String url, String id, String secret) {
        MqttConnectionConfig config = new MqttConnectionConfig();
        config.brokerUrl = url;
        config.accessClientId = id;
        config.accessClientSecret = secret;
        return config;
    }

    @Test
    public void aCompleteTokenGoesOnlyOverSecureWebSockets() {
        Properties headers = config("wss://mqtt.example.com:443/mqtt", "id.access", "s3cret").accessHeaders();
        assertEquals("id.access", headers.getProperty("CF-Access-Client-Id"));
        assertEquals("s3cret", headers.getProperty("CF-Access-Client-Secret"));
        assertEquals(2, headers.size());

        assertNull("in the clear", config("ws://mqtt.example.com:80/mqtt", "id.access", "s3cret").accessHeaders());
        assertNull(config("ssl://mqtt.example.com:8883", "id.access", "s3cret").accessHeaders());
        assertNull(config("wss://mqtt.example.com:443/mqtt", "id.access", "").accessHeaders());
        assertNull(config("wss://mqtt.example.com:443/mqtt", "", "s3cret").accessHeaders());
        assertNull(new MqttConnectionConfig().accessHeaders());
    }

    @Test
    public void theSecretIsNeverShown() {
        MqttConnectionConfig config = config("wss://mqtt.example.com:443/mqtt", "id.access", "s3cret-value");
        JSONObject safe = config.toSafeJson();
        assertEquals("id.access", safe.optString("accessClientId"));
        assertEquals("••••ue", safe.optString("accessClientSecret"));
        assertFalse(config.toString().contains("s3cret"));
        assertFalse(config.toString().contains("id.access"));
    }

    @Test
    public void theTokenSurvivesSavingAndOldConnectionsHaveNone() {
        MqttConnectionConfig config = config("wss://mqtt.example.com:443/mqtt", "id.access", "s3cret-value");
        MqttConnectionConfig loaded = MqttConnectionConfig.fromJson(config.toJson());
        assertEquals("id.access", loaded.accessClientId);
        assertEquals("s3cret-value", loaded.accessClientSecret);
        assertNull(MqttConnectionConfig.fromJson(new JSONObject()).accessHeaders());
    }
}
