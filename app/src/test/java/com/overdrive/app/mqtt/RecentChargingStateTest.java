package com.overdrive.app.mqtt;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.overdrive.app.byd.BydVehicleData;
import com.overdrive.app.monitor.ChargingStateData;

import org.junit.Test;

public class RecentChargingStateTest {
    private final ChargingStateData last = new ChargingStateData(1);

    private static BydVehicleData gun(int state) {
        BydVehicleData.Builder b = new BydVehicleData.Builder();
        b.chargingGunState(state);
        return b.build();
    }

    @Test
    public void aReadingThatFailsOnceKeepsTheLastState() {
        assertSame(last, MqttConnectionManager.recentChargingState(last, 5_000L, gun(2)));
    }

    @Test
    public void anOldStateIsNotKept() {
        assertNull(MqttConnectionManager.recentChargingState(last, 30_001L, gun(2)));
        assertNull(MqttConnectionManager.recentChargingState(last, -1L, gun(2)));
        assertNull(MqttConnectionManager.recentChargingState(null, 5_000L, gun(2)));
    }

    @Test
    public void anUnpluggedCarIsNotCharging() {
        assertNull(MqttConnectionManager.recentChargingState(last, 5_000L, gun(1)));
        assertNull(MqttConnectionManager.recentChargingState(last, 5_000L, null));
    }
}
