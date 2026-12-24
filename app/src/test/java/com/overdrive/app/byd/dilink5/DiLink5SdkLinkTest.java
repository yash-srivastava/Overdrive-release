package com.overdrive.app.byd.dilink5;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.hardware.bydauto.TsManagerImpl;

import com.ts.lib.caradapter.CarAdapterManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class DiLink5SdkLinkTest {
    private final Context context = new ContextWrapper(null) {
        @Override public Context getApplicationContext() { return this; }
    };
    private final CarAdapterManager car = new CarAdapterManager();

    @Before public void setUp() {
        CarAdapterManager.testInstance = car;
    }

    @After public void tearDown() {
        TsManagerImpl.testInstance = null;
        DiLink5SdkLink.check(context);
        CarAdapterManager.testInstance = null;
    }

    @Test public void aConnectionTheSdkMissedIsPassedOnToItOnce() {
        car.bind();
        TsManagerImpl sdk = TsManagerImpl.testInstance = TsManagerImpl.startingDown(car);
        assertFalse(sdk.isConnected());

        for (int i = 1; i < DiLink5SdkLink.MISSED_CHECKS; i++) assertFalse(DiLink5SdkLink.check(context));
        assertFalse("a few checks may fall inside a normal connection", sdk.isConnected());
        assertTrue(DiLink5SdkLink.check(context));
        assertTrue(sdk.isConnected());

        for (int i = 0; i < 4; i++) assertFalse(DiLink5SdkLink.check(context));
        assertEquals(1, sdk.announcements);
    }

    @Test public void onlyTheSdkIsTold() {
        int[] others = {0};
        car.setOnManagerConnChangedListener(bound -> others[0]++);
        car.bind();
        TsManagerImpl.testInstance = TsManagerImpl.startingDown(car);
        for (int i = 1; i < DiLink5SdkLink.MISSED_CHECKS; i++) DiLink5SdkLink.check(context);
        assertTrue(DiLink5SdkLink.check(context));
        assertEquals(1, others[0]);
    }

    @Test public void aServiceThatIsReallyDownIsLeftAlone() {
        TsManagerImpl sdk = TsManagerImpl.testInstance = TsManagerImpl.startingDown(car);
        for (int i = 0; i < 5; i++) assertFalse(DiLink5SdkLink.check(context));
        assertEquals(0, sdk.announcements);
    }

    @Test public void anSdkCreatedBeforeTheConnectionNeedsNoHelp() {
        TsManagerImpl sdk = TsManagerImpl.testInstance = TsManagerImpl.startingDown(car);
        car.bind();
        for (int i = 0; i < 5; i++) assertFalse(DiLink5SdkLink.check(context));
        assertEquals(1, sdk.announcements);
    }

    @Test public void aMissingSdkIsHarmless() {
        CarAdapterManager.testInstance = null;
        DiLink5SdkLink.prepare(context);
        assertFalse(DiLink5SdkLink.check(context));
        assertFalse(DiLink5SdkLink.check(null));
    }
}
