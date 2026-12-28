package com.overdrive.app.automation.action;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class AppCommandActionTest {
    @Test public void ownNamespaceOfAnOrdinaryAppIsAllowed() {
        assertNull(AppCommandAction.refusal("com.example.phone", "com.example.phone.UP"));
    }

    @Test public void systemAndVendorPackagesAreRefused() {
        assertNotNull(AppCommandAction.refusal("android", "android.intent.action.REBOOT"));
        assertNotNull(AppCommandAction.refusal("com.android.settings", "com.android.settings.X"));
        assertNotNull(AppCommandAction.refusal("com.byd.launcher", "com.byd.launcher.X"));
    }

    @Test public void actionOutsideTheTargetNamespaceIsRefused() {
        assertNotNull(AppCommandAction.refusal("com.example.phone", "android.intent.action.CALL"));
        assertNotNull(AppCommandAction.refusal("com.example.phone", "com.example.phoneX.UP"));
        assertNotNull(AppCommandAction.refusal("com.example.phone", "com.example.phone."));
    }
}
