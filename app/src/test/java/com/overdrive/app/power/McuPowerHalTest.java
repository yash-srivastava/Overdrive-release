package com.overdrive.app.power;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.content.Context;
import android.content.ContextWrapper;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class McuPowerHalTest {

    public static final class FakePowerDevice {
        static volatile FakePowerDevice nextInstance;
        static volatile RuntimeException nextFailure;
        static final AtomicInteger getInstanceCalls = new AtomicInteger();

        int mcuStatus = 1;

        public static FakePowerDevice getInstance(Context ctx) {
            getInstanceCalls.incrementAndGet();
            RuntimeException failure = nextFailure;
            if (failure != null) {
                throw failure;
            }
            return nextInstance;
        }

        public int getMcuStatus() {
            return mcuStatus;
        }
    }

    @Before
    public void setUp() {
        FakePowerDevice.nextInstance = null;
        FakePowerDevice.nextFailure = null;
        FakePowerDevice.getInstanceCalls.set(0);
        McuPowerHal.setPowerClassProbeForTest(null);
        McuPowerHal.setAppContext(null);
    }

    @After
    public void tearDown() {
        McuPowerHal.setPowerClassProbeForTest(null);
        McuPowerHal.setAppContext(null);
    }

    @Test
    public void missingPowerDeviceClassIsNegativeCachedAcrossCalls() {
        AtomicInteger probes = new AtomicInteger();
        McuPowerHal.setPowerClassProbeForTest(name -> {
            probes.incrementAndGet();
            throw new ClassNotFoundException(name);
        });
        McuPowerHal.setAppContext(new ContextWrapper(null));
        McuPowerHal.Di5LeaseToken token = McuPowerHal.newDi5LeaseToken(1L, () -> true);

        assertEquals(Integer.MIN_VALUE, McuPowerHal.writeMcuPowerHoldForLease(token, true));
        assertEquals(-1, McuPowerHal.readMcuStatusForLease(token));
        assertFalse(McuPowerHal.wakeUpMcuForLease(token));
        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(Integer.MIN_VALUE, McuPowerHal.writeMcuPowerHoldForLease(token, false));
        assertEquals(1, probes.get());
    }

    @Test
    public void ensureAppContextPreservesNegativeCacheAndSetAppContextResetsIt() {
        AtomicInteger probes = new AtomicInteger();
        McuPowerHal.setPowerClassProbeForTest(name -> {
            probes.incrementAndGet();
            throw new ClassNotFoundException(name);
        });
        McuPowerHal.setAppContext(new ContextWrapper(null));

        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(1, probes.get());

        McuPowerHal.ensureAppContext(new ContextWrapper(null));
        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(1, probes.get());

        McuPowerHal.setAppContext(new ContextWrapper(null));
        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(2, probes.get());
    }

    @Test
    public void nullAppContextDoesNotProbeOrNegativeCache() {
        AtomicInteger probes = new AtomicInteger();
        FakePowerDevice instance = new FakePowerDevice();
        instance.mcuStatus = 4;
        FakePowerDevice.nextInstance = instance;
        McuPowerHal.setPowerClassProbeForTest(name -> {
            probes.incrementAndGet();
            return FakePowerDevice.class;
        });

        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(0, probes.get());

        McuPowerHal.setAppContext(new ContextWrapper(null));
        assertEquals(4, McuPowerHal.readMcuStatus());
        assertEquals(1, probes.get());
        assertEquals(4, McuPowerHal.readMcuStatus());
        assertEquals(1, probes.get());
        assertEquals(1, FakePowerDevice.getInstanceCalls.get());
    }

    @Test
    public void transientFailureDoesNotNegativeCacheAndRecovers() {
        AtomicInteger probes = new AtomicInteger();
        McuPowerHal.setPowerClassProbeForTest(name -> {
            probes.incrementAndGet();
            return FakePowerDevice.class;
        });
        McuPowerHal.setAppContext(new ContextWrapper(null));

        FakePowerDevice.nextInstance = null;
        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(1, probes.get());

        FakePowerDevice.nextFailure = new IllegalStateException("transient HAL error");
        assertEquals(-1, McuPowerHal.readMcuStatus());
        assertEquals(2, probes.get());

        FakePowerDevice.nextFailure = null;
        FakePowerDevice instance = new FakePowerDevice();
        instance.mcuStatus = 1;
        FakePowerDevice.nextInstance = instance;
        assertEquals(1, McuPowerHal.readMcuStatus());
        assertEquals(3, probes.get());

        assertEquals(1, McuPowerHal.readMcuStatus());
        assertEquals(3, probes.get());
        assertEquals(3, FakePowerDevice.getInstanceCalls.get());
    }
}
