package com.overdrive.app.monitor;

import static org.junit.Assert.assertEquals;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GpuMaxFrequencySamplerTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static void write(File file, String value) throws Exception {
        Files.write(file.toPath(), value.getBytes(StandardCharsets.US_ASCII));
    }

    @Test public void liveCapOverridesCachedTableAndTracksChanges() throws Exception {
        File policy = new File(temp.getRoot(), "max_freq");
        File table = temp.newFile("available_frequencies");
        write(table, "257000000 bad 650000000 400000000\n");
        GpuMaxFrequencySampler sampler = new GpuMaxFrequencySampler(new File[]{policy}, new File[]{table});
        assertEquals(650000000L, sampler.readMaxRaw());
        write(policy, "500000000\n");
        assertEquals(500000000L, sampler.readMaxRaw());
        write(policy, "400000000\n");
        assertEquals(400000000L, sampler.readMaxRaw());
        Files.delete(table.toPath());
        write(policy, "invalid\n");
        assertEquals(650000000L, sampler.readMaxRaw());
    }

    @Test public void liveCapRecoversAfterNoSourceWasInitiallyReadable() throws Exception {
        File policy = new File(temp.getRoot(), "max_freq");
        File table = new File(temp.getRoot(), "available_frequencies");
        GpuMaxFrequencySampler sampler = new GpuMaxFrequencySampler(new File[]{policy}, new File[]{table});
        assertEquals(-1L, sampler.readMaxRaw());
        write(policy, "450000000\n");
        assertEquals(450000000L, sampler.readMaxRaw());
        Files.delete(policy.toPath());
        assertEquals(-1L, sampler.readMaxRaw());
    }
    @Test public void missingTableIsRetriedAfterBoundedMonotonicInterval() throws Exception {
        File policy = new File(temp.getRoot(), "max_freq");
        File table = new File(temp.getRoot(), "available_frequencies");
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
        GpuMaxFrequencySampler sampler = new GpuMaxFrequencySampler(
                new File[]{policy}, new File[]{table}, now::get);
        assertEquals(-1L, sampler.readMaxRaw());
        write(table, "200000000 650000000\n");
        now.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(29));
        assertEquals(-1L, sampler.readMaxRaw());
        now.set(java.util.concurrent.TimeUnit.SECONDS.toNanos(30));
        assertEquals(650000000L, sampler.readMaxRaw());
        write(policy, "400000000\n");
        assertEquals(400000000L, sampler.readMaxRaw());
    }
}
