package com.overdrive.app.monitor;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import com.overdrive.app.byd.BydVehicleData;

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
        assertSame(last, ChargingStateData.keepRecent(last, 5_000L, gun(2)));
    }

    @Test
    public void anOldStateIsNotKept() {
        assertNull(ChargingStateData.keepRecent(last, 30_001L, gun(2)));
        assertNull(ChargingStateData.keepRecent(last, -1L, gun(2)));
        assertNull(ChargingStateData.keepRecent(null, 5_000L, gun(2)));
    }

    @Test
    public void anUnpluggedCarIsNotCharging() {
        assertNull(ChargingStateData.keepRecent(last, 5_000L, gun(1)));
        assertNull(ChargingStateData.keepRecent(last, 5_000L, null));
    }
}
