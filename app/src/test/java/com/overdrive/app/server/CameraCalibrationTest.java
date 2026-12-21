package com.overdrive.app.server;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class CameraCalibrationTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void mapsOnlySupportedCars() {
        assertEquals("sc2e2", CameraCalibration.projectFor(91));
        assertNull(CameraCalibration.projectFor(18));
        assertNull(CameraCalibration.projectFor(-1));
    }

    @Test public void preservesUtf8AndCachesOnlySuccessfulReadsByProject() throws IOException {
        File apk = temp.newFile();
        CameraCalibration calibration = new CameraCalibration(apk);
        String yaml = "angle: 90°\r\n";
        writeZip(apk, yaml.getBytes(StandardCharsets.UTF_8));
        assertNull(calibration.read("sc2eh"));
        assertEquals(yaml, calibration.read("sc2e2"));
        writeZip(apk, new byte[0]);
        assertEquals(yaml, calibration.read("sc2e2"));
        assertNull(calibration.read("sc2eh"));
    }

    @Test public void rejectsOversizeAndAllowsRetryAtLimit() throws IOException {
        File apk = temp.newFile();
        CameraCalibration calibration = new CameraCalibration(apk);
        int limit = 256 * 1024;
        writeZip(apk, new byte[limit + 1]);
        assertThrows(IOException.class, () -> calibration.read("sc2e2"));
        writeZip(apk, new byte[limit]);
        assertEquals(limit, calibration.read("sc2e2").length());
    }

    private static void writeZip(File apk, byte[] content) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("assets/resource_byd/sc2e2/CarModel/calib_config/avm_config.yaml"));
            zip.write(content);
            zip.closeEntry();
        }
    }
}
