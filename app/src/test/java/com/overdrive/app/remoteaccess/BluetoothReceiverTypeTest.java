package com.overdrive.app.remoteaccess;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.overdrive.app.remoteaccess.fakebt.SynchronousResultReceiver;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** #1860: the receiver type comes from the binder signatures on every car, not from a name list. */
public class BluetoothReceiverTypeTest {

    interface FakeGatt {
        void registerClient(String uuid, Object callback, boolean opportunistic, Object source,
                SynchronousResultReceiver receiver);
        void readRemoteRssi(int client, String address, Object source, SynchronousResultReceiver receiver);
    }

    interface NoReceiverGatt {
        int readRemoteRssi(int client, String address);
    }

    @Test
    public void takesTheTypeTheMethodsActuallyAccept() {
        assertSame(SynchronousResultReceiver.class,
                BluetoothNativeCall.receiverTypeIn(FakeGatt.class.getMethods()));
        assertNull(BluetoothNativeCall.receiverTypeIn(NoReceiverGatt.class.getMethods()));
    }

    @Test
    public void signatureLookupIsNoLongerLimitedToByd100f() throws Exception {
        Path p = Paths.get("app/src/main/java/com/overdrive/app/remoteaccess/BluetoothNativeCall.java");
        if (!Files.exists(p)) p = Paths.get("..").resolve(p);
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        String body = src.substring(src.indexOf("static Class<?> frameworkReceiverType()"),
                src.indexOf("static Class<?> receiverTypeIn(Method[] methods)"));
        assertFalse(body.contains("isByd100f()"));
        assertTrue(body.indexOf("receiverTypeIn(") < body.indexOf("\"com.android.modules.utils.SynchronousResultReceiver\""));
    }
}
