package com.overdrive.app.storage.removable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.File;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SeekableFileReaderTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void zeroLengthReadsStillValidateBufferAndPreservePosition() throws Exception {
        File file = temp.newFile();
        Files.write(file.toPath(), new byte[]{10, 20});
        try (SeekableFileReader reader = new SeekableFileReader(file)) {
            byte[] buffer = new byte[2];
            assertThrows(NullPointerException.class, () -> reader.read(null, 0, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.read(buffer, -1, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> reader.read(buffer, 3, 0));
            assertEquals(0, reader.read(buffer, buffer.length, 0));
            assertEquals(10, reader.readUnsignedByte());
            assertEquals(20, reader.readUnsignedByte());
            assertEquals(0, reader.read(buffer, 0, 0));
            assertEquals(-1, reader.read(buffer));
        }
    }
    @Test public void negativeSeekDoesNotPoisonReaderPosition() throws Exception {
        File file = temp.newFile();
        Files.write(file.toPath(), new byte[]{10, 20});
        try (SeekableFileReader reader = new SeekableFileReader(file)) {
            assertEquals(10, reader.readUnsignedByte());
            assertThrows(IllegalArgumentException.class, () -> reader.seek(-1));
            assertEquals(20, reader.readUnsignedByte());
            reader.seek(10);
            assertEquals(-1, reader.read(new byte[1]));
            reader.seek(0);
            assertEquals(10, reader.readUnsignedByte());
        }
    }
}
