package com.overdrive.app.monitor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Live GPU limits first, cached static frequency table only as a fallback. */
final class GpuMaxFrequencySampler {
    private final File[] policyPaths;
    private final File[] tablePaths;
    private static final long TABLE_RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);
    private final LongSupplier nanoTime;
    // 0 = unresolved, -1 = temporarily unavailable, positive = table maximum.
    private long cachedTableMax;
    private long lastTableAttemptNanos;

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
        this(policyPaths, tablePaths, System::nanoTime);
    }

    GpuMaxFrequencySampler(File[] policyPaths, File[] tablePaths, LongSupplier nanoTime) {
        this.policyPaths = policyPaths;
        this.tablePaths = tablePaths;
        this.nanoTime = nanoTime;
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
        if (cachedTableMax > 0) return cachedTableMax;
        long now = nanoTime.getAsLong();
        if (cachedTableMax < 0 && now - lastTableAttemptNanos < TABLE_RETRY_NANOS) return -1;
        lastTableAttemptNanos = now;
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
