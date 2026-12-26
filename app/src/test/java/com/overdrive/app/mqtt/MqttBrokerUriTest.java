package com.overdrive.app.mqtt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** However the broker is typed, its address has one port, so the host can be read from it (#2722). */
public class MqttBrokerUriTest {

    private static String uri(String typed) {
        MqttConnectionConfig config = new MqttConnectionConfig();
        config.brokerUrl = typed;
        config.port = 1883;
        return config.getBrokerUri();
    }

    @Test
    public void aTypedPortIsNotAddedAgain() {
        assertEquals("tcp://100.101.102.103:1883", uri("100.101.102.103:1883"));
        assertEquals("tcp://broker.example.ts.net:1884", uri("broker.example.ts.net:1884"));
        assertEquals("tcp://[::1]:1883", uri("[::1]:1883"));
        assertEquals("wss://broker.example.com:443/mqtt", uri("wss://broker.example.com:443/mqtt"));
        assertTrue(MqttPublisherService.isLoopbackBroker(uri("127.0.0.1:1883")));
    }

    @Test
    public void aMissingPortStillComesFromItsField() {
        assertEquals("tcp://192.168.1.10:1883", uri("192.168.1.10"));
        assertEquals("tcp://broker.example.com:1883", uri("broker.example.com/"));
        assertEquals("ssl://broker.example.com:1883", uri("ssl://broker.example.com"));
    }
}
