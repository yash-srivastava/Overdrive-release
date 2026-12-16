package com.overdrive.app.mqtt;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Brokers on the head unit itself skip the SOCKS proxy on every transport. */
public class MqttLoopbackBrokerTest {

    @Test
    public void loopbackBrokersAreDetectedForEveryScheme() {
        assertTrue(MqttPublisherService.isLoopbackBroker("tcp://127.0.0.1:1883"));
        assertTrue(MqttPublisherService.isLoopbackBroker("ssl://127.0.0.2:8883"));
        assertTrue(MqttPublisherService.isLoopbackBroker("ws://localhost:9001/mqtt"));
        assertTrue(MqttPublisherService.isLoopbackBroker("wss://[::1]:443/mqtt"));
    }

    @Test
    public void otherBrokersKeepTheProxy() {
        assertFalse(MqttPublisherService.isLoopbackBroker("tcp://192.168.1.10:1883"));
        assertFalse(MqttPublisherService.isLoopbackBroker("wss://broker.example.com:443/mqtt"));
        assertFalse(MqttPublisherService.isLoopbackBroker("tcp://127.0.0.1.example.com:1883"));
        assertFalse(MqttPublisherService.isLoopbackBroker("not a uri"));
    }
}
