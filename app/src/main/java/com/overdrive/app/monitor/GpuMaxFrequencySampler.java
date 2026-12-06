package com.overdrive.app.monitor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/** Live GPU limits first, cached static frequency table only as a fallback. */
final class GpuMaxFrequencySampler {
    private final File[] policyPaths;
    private final File[] tablePaths;
    // 0 = unresolved, -1 = unavailable, positive = table maximum (raw sysfs units).
    private long cachedTableMax;

    GpuMaxFrequencySampler() {
        this(new File[]{
                new File("/sys/class/kgsl/kgsl-3d0/max_gpuclk"),
                new File("/sys/class/kgsl/kgsl-3d0/devfreq/max_freq"),
                new File("/sys/class/devfreq/kgsl-3d0/max_freq"),
                new File("/sys/devices/platform/mali.0/max_clock"),
                new File("/sys/class/misc/mali0/device/max_clock")
        }, new File[]{
                new File("/sys/class/kgsl/kgsl-3d0/gpu_available_frequencies"),
                new File("/sys/class/kgsl/kgsl-3d0/devfreq/available_frequencies")
        });
    }

    GpuMaxFrequencySampler(File[] policyPaths, File[] tablePaths) {
        this.policyPaths = policyPaths;
        this.tablePaths = tablePaths;
    }

    long readMaxRaw() {
        // A policy file can become readable later and its cap can change at runtime.
        for (File path : policyPaths) {
            try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
                String line = reader.readLine();
                if (line == null) continue;
                long value = Long.parseLong(line.trim());
                if (value > 0) return value;
            } catch (Exception ignored) {}
        }
        if (cachedTableMax != 0) return cachedTableMax;
        for (File path : tablePaths) {
            try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
                String line = reader.readLine();
                if (line == null) continue;
                long max = 0;
                for (String token : line.trim().split("\\s+")) {
                    try {
                        max = Math.max(max, Long.parseLong(token));
                    } catch (NumberFormatException ignored) {}
                }
                if (max > 0) {
                    cachedTableMax = max;
                    return max;
                }
            } catch (Exception ignored) {}
        }
        cachedTableMax = -1;
        return cachedTableMax;
    }
}
