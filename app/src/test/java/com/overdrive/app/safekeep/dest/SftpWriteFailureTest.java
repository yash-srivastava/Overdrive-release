package com.overdrive.app.safekeep.dest;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpException;
import org.junit.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class SftpWriteFailureTest {
    private static final DestError NETWORK = new DestError(DestError.Kind.NETWORK, "SFTP write failed");

    @Test public void closedOrTimedOutTransportDoesNotTriggerAnotherRemoteCall() {
        for (Throwable cause : new Throwable[]{
                new IOException("inputstream is closed"),
                new IOException("Stream closed"),
                new IOException("wrapper", new SocketTimeoutException()),
                new SocketException("Connection reset"),
                new EOFException(),
                new SftpException(ChannelSftp.SSH_FX_FAILURE, "wrapper",
                        new IOException("inputstream is closed"))}) {
            assertFalse(cause.toString(), SftpDestination.shouldProbeDisk(NETWORK, cause));
        }
    }

    @Test public void brokenTransportDefersOtherUploadsToTheSameDestination() {
        for (Throwable cause : new Throwable[]{
                new IOException("Broken pipe"),
                new IOException("Connection reset"),
                new SocketException("Connection reset"),
                new IOException("wrapper", new SocketTimeoutException()),
                new SftpException(ChannelSftp.SSH_FX_FAILURE, "wrapper",
                        new IOException("inputstream is closed"))}) {
            DestError error = SftpDestination.writeTransportError(NETWORK, cause);
            assertEquals(DestError.Kind.NETWORK, error.kind);
            assertEquals(NETWORK.getMessage(), error.getMessage());
            assertEquals(30_000L, error.destinationBackoffMs);
            assertFalse(SftpDestination.shouldProbeDisk(error, cause));
        }
    }

    @Test public void ambiguousOrLocalErrorsDoNotHoldSiblingUploads() {
        for (Throwable cause : new Throwable[]{
                new SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure"),
                new IOException("source ended early"), new EOFException(),
                new IOException("Stream closed"), new IOException("interrupted")}) {
            assertSame(NETWORK, SftpDestination.writeTransportError(NETWORK, cause));
        }
        for (DestError.Kind kind : new DestError.Kind[]{
                DestError.Kind.PERMANENT, DestError.Kind.QUOTA_FULL, DestError.Kind.ABORTED}) {
            DestError known = new DestError(kind, "known");
            assertSame(known, SftpDestination.writeTransportError(known, new IOException("Broken pipe")));
        }
    }

    @Test public void genericServerFailureCanStillBeCheckedForDiskSpace() {
        assertTrue(SftpDestination.shouldProbeDisk(NETWORK,
                new SftpException(ChannelSftp.SSH_FX_FAILURE, "Failure")));
    }

    @Test public void knownErrorsAreNotOverwrittenByDiskProbe() {
        for (DestError.Kind kind : new DestError.Kind[]{
                DestError.Kind.PERMANENT, DestError.Kind.QUOTA_FULL, DestError.Kind.ABORTED}) {
            assertFalse(SftpDestination.shouldProbeDisk(new DestError(kind, "known"), new IOException()));
        }
    }
}
