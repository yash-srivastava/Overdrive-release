package com.overdrive.app.server;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class CameraCalibration {
    private static final int MAX_BYTES = 256 * 1024;
    private final File apk;
    private String cachedProject;
    private String cachedConfig;

    CameraCalibration(File apk) {
        this.apk = apk;
    }

    // Mirrors the car's surround-view app for projects with a model calibration.
    static String projectFor(int carType) {
        switch (carType) {
            case 91: return "sc2e2";
            case 125: case 126: case 128: case 129: case 135: case 138:
            case 216: case 426: return "sc2eh";
            case 191: return "ewe";
            case 197: return "hce25";
            case 198: return "hch25";
            case 209: case 210: case 213: case 214: case 217: case 218: case 459: return "hcepa";
            case 235: case 242: case 243: case 250: case 259: case 260: case 472: return "mchh";
            case 266: return "ufejkl";
            case 276: return "sa6hd";
            case 286: case 290: case 295: case 297: case 298: case 304: case 501: return "hceh";
            case 326: return "ha5hd";
            case 335: return "sa6h";
            case 373: return "hchrd";
            case 387: return "mche";
            case 418: return "sc3ep";
            case 510: return "ha3hu";
            default: return null;
        }
    }

    synchronized String read(String project) throws IOException {
        if (project.equals(cachedProject)) return cachedConfig;
        String path = "assets/resource_byd/" + project + "/CarModel/calib_config/avm_config.yaml";
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry(path);
            if (entry == null) return null;
            if (entry.getSize() > MAX_BYTES) throw new IOException("Calibration too large");
            try (InputStream in = zip.getInputStream(entry)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (count > MAX_BYTES - bytes.size()) throw new IOException("Calibration too large");
                    bytes.write(buffer, 0, count);
                }
            }
        }
        cachedConfig = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        cachedProject = project;
        return cachedConfig;
    }
}
