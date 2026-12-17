package com.overdrive.app.safekeep.dest;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMBApiException;

import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SmbDestinationTest {
    @Test
    public void normalizesShareRelativePaths() {
        assertEquals("", SmbDestination.relative(""));
        assertEquals("Car\\Events\\clip.mp4", SmbDestination.relative("/Car/Events/clip.mp4"));
        assertEquals("Car\\Trips", SmbDestination.relative("Car\\Trips"));
    }

    @Test
    public void rejectsTraversalAndWindowsSpecialPaths() {
        for (String path : new String[]{"../outside", "Car\\..\\outside", "Car/./file",
                "Car/.. /file", "file:stream", "Car/*.mp4", "Car/file.", "Car/file "}) {
            try {
                SmbDestination.relative(path);
                fail("Accepted invalid SMB path: " + path);
            } catch (IllegalArgumentException expected) {
                // Invalid paths must not reach the share.
            }
        }
    }

    @Test
    public void reportsStageAndTypesWithoutExceptionMessages() {
        Exception failure = new IOException("private server name",
                new SocketTimeoutException("private connection details"));
        DestError error = SmbDestination.map("connect/negotiate", failure);
        assertEquals(DestError.Kind.NETWORK, error.kind);
        assertEquals("SMB connect/negotiate failed: IOException -> SocketTimeoutException",
                error.getMessage());
    }

    @Test
    public void retainsWrappedSmbStatusAndRetryClassification() {
        NtStatus[] statuses = {NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_BAD_NETWORK_NAME,
                NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_DISK_FULL, NtStatus.STATUS_IO_TIMEOUT};
        DestError.Kind[] kinds = {DestError.Kind.AUTH_EXPIRED, DestError.Kind.PERMANENT,
                DestError.Kind.PERMANENT, DestError.Kind.QUOTA_FULL, DestError.Kind.NETWORK};
        for (int i = 0; i < statuses.length; i++) {
            SMBApiException cause = new SMBApiException(statuses[i].getValue(), null,
                    "private share details", null);
            for (Exception failure : new Exception[]{cause, new IOException("wrapper", cause)}) {
                DestError error = SmbDestination.map("connect share", failure);
                assertEquals(kinds[i], error.kind);
                assertEquals("SMB connect share failed: " + statuses[i], error.getMessage());
            }
        }
    }

    @Test
    public void preservesPreviouslyMappedErrors() {
        DestError failure = SmbDestination.map("authenticate", new IOException());
        assertSame(failure, SmbDestination.map("create test directory", failure));
    }

    @Test
    public void cleanupFailureDoesNotReplacePrimaryProbeFailure() throws Exception {
        IOException writeFailure = new IOException("write failure");
        AtomicBoolean attempted = new AtomicBoolean();
        try (AutoCloseable cleanup = SmbDestination.probeCleanup(() -> {
            attempted.set(true);
            throw new IllegalStateException("private file details");
        })) {
            throw writeFailure;
        } catch (IOException error) {
            assertSame(writeFailure, error);
            assertTrue(attempted.get());
            assertEquals(1, error.getSuppressed().length);
            assertEquals("SMB delete test file failed: IllegalStateException",
                    error.getSuppressed()[0].getMessage());
        }
    }

    @Test
    public void cleanupFailureAloneReportsDeleteStage() throws Exception {
        try (AutoCloseable cleanup = SmbDestination.probeCleanup(() -> {
            throw new IllegalStateException("private file details");
        })) {
            // Successful write and close.
        } catch (DestError error) {
            assertEquals(DestError.Kind.NETWORK, error.kind);
            assertEquals("SMB delete test file failed: IllegalStateException", error.getMessage());
            return;
        }
        fail("Expected cleanup failure");
    }
}
