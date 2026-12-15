package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiskIoCollectorTest {

    @Test
    public void shouldParseDiskstatsPhysicalDisksOnly() {
        List<String> lines = Arrays.asList(
            "   7       0 loop0 100 0 2000 10 0 0 0 0 0 10 10 0 0 0 0 0 0",
            " 259       0 nvme0n1 1000 50 8000 300 2000 100 16000 400 0 500 700 0 0 0 0 0 0",
            " 259       1 nvme0n1p1 900 50 7000 290 1900 100 15000 390 0 480 680 0 0 0 0 0 0",
            " 253       0 dm-0 900 0 7000 290 1900 0 15000 390 0 480 680 0 0 0 0 0 0",
            "   8       0 sda 10 0 80 3 20 0 160 4 0 5 7");
        DiskIoCollector.Counters counters = DiskIoCollector.parseDiskstats(lines,
            name -> name.equals("nvme0n1") || name.equals("sda"));
        assertEquals(1010L, counters.readOps);
        assertEquals(2020L, counters.writeOps);
        assertEquals(8080L * 512L, counters.readBytes);
        assertEquals(16160L * 512L, counters.writeBytes);
    }

    @Test
    public void shouldCountAllDiskstatsDevicesIfNoPhysicalOneIsKnown() {
        List<String> lines = Arrays.asList(
            " 253       0 dm-0 1 0 2 0 3 0 4 0 0 0 0",
            " 253       1 dm-1 10 0 20 0 30 0 40 0 0 0 0");
        DiskIoCollector.Counters counters = DiskIoCollector.parseDiskstats(lines, name -> false);
        assertEquals(11L, counters.readOps);
        assertEquals(33L, counters.writeOps);
        assertEquals(22L * 512L, counters.readBytes);
        assertEquals(44L * 512L, counters.writeBytes);
    }

    @Test
    public void shouldParseCgroupIoStat() {
        List<String> lines = Arrays.asList(
            "259:0 rbytes=4096 wbytes=8192 rios=1 wios=2 dbytes=0 dios=0",
            "253:0 rbytes=4096 wbytes=8192 rios=1 wios=2 dbytes=0 dios=0",
            "8:0 rbytes=100 wbytes=200 rios=3 wios=4");
        DiskIoCollector.Counters counters = DiskIoCollector.parseCgroupIoStat(lines,
            device -> !device.startsWith("253:"));
        assertEquals(4L, counters.readOps);
        assertEquals(6L, counters.writeOps);
        assertEquals(4196L, counters.readBytes);
        assertEquals(8392L, counters.writeBytes);

        DiskIoCollector.Counters empty = DiskIoCollector.parseCgroupIoStat(Collections.emptyList(), device -> true);
        assertEquals(0L, empty.readOps);
        assertEquals(0L, empty.writeBytes);
    }

    @Test
    public void shouldParseIoreg() throws IOException {
        List<String> lines = Arrays.asList(
            "+-o IOBlockStorageDriver  <class IOBlockStorageDriver, id 0x100000abc, registered, matched, active>",
            "    {",
            "      \"Statistics\" = {\"Operations (Write)\"=40,\"Latency Time (Write)\"=0,\"Bytes (Read)\"=8000,"
                + "\"Errors (Write)\"=0,\"Total Time (Read)\"=46,\"Operations (Read)\"=30,\"Bytes (Write)\"=7000}",
            "    }",
            "      \"Statistics\" = {\"Operations (Write)\"=0,\"Bytes (Read)\"=100,\"Operations (Read)\"=1,"
                + "\"Bytes (Write)\"=0}");
        DiskIoCollector.Counters counters = DiskIoCollector.parseIoreg(lines);
        assertEquals(31L, counters.readOps);
        assertEquals(40L, counters.writeOps);
        assertEquals(8100L, counters.readBytes);
        assertEquals(7000L, counters.writeBytes);
    }

    @Test
    public void shouldFailIoregWithoutStatistics() {
        assertThrows(IOException.class, () -> DiskIoCollector.parseIoreg(Collections.singletonList("")));
    }

    @Test
    public void shouldFillDiskRatesFromSparseSamples() {
        // metrics every 250 ms, disk samples every second (macOS)
        List<BuildData.Metric> metrics = new ArrayList<>();
        for (int i = 0; i <= 16; i++) {
            metrics.add(metric(i * 0.25d));
        }
        double[] sampleTimes = {0d, 1d, 2d, 3d, 4d};
        DiskIoCollector.Counters[] counters = new DiskIoCollector.Counters[sampleTimes.length];
        for (int k = 0; k < sampleTimes.length; k++) {
            // a steady 10 op/s and 1 MiB/s of reads, 2 op/s and 0.5 MiB/s of writes
            counters[k] = new DiskIoCollector.Counters(100L + 10L * k, 50L + 2L * k,
                (1L << 30) + (1L << 20) * k, (1L << 29) + (1L << 19) * k);
        }
        MetricsCollector.fillDiskIo(metrics, sampleTimes, counters);
        for (int i = 1; i < metrics.size(); i++) {
            BuildData.Metric metric = metrics.get(i);
            assertEquals(new BigDecimal("1.000"), metric.getDiskRead());
            assertEquals(new BigDecimal("0.500"), metric.getDiskWrite());
            assertEquals(new BigDecimal("10.00"), metric.getDiskReadOps());
            assertEquals(new BigDecimal("2.00"), metric.getDiskWriteOps());
        }
    }

    @Test
    public void shouldIgnoreDecreasingCounters() {
        List<BuildData.Metric> metrics = Arrays.asList(metric(0d), metric(0.5d), metric(1d));
        MetricsCollector.fillDiskIo(metrics, new double[] {0d, 1d}, new DiskIoCollector.Counters[] {
            new DiskIoCollector.Counters(100L, 100L, 100L, 100L),
            new DiskIoCollector.Counters(50L, 50L, 50L, 50L)});
        metrics.forEach(metric -> {
            assertNotNull(metric.getDiskRead());
            assertEquals(0, BigDecimal.ZERO.compareTo(metric.getDiskRead()));
            assertEquals(0, BigDecimal.ZERO.compareTo(metric.getDiskWriteOps()));
        });
    }

    @Test
    public void shouldKeepDiskRatesAbsentWithoutSamples() {
        List<BuildData.Metric> metrics = Arrays.asList(metric(0d), metric(0.25d));
        MetricsCollector.fillDiskIo(metrics, new double[] {0d}, new DiskIoCollector.Counters[] {
            new DiskIoCollector.Counters(1L, 1L, 1L, 1L)});
        metrics.forEach(metric -> assertNull(metric.getDiskRead()));
    }

    private static BuildData.Metric metric(double t) {
        return new BuildData.Metric(BigDecimal.valueOf(t), 1, BigDecimal.TEN, BigDecimal.TEN, false, BigDecimal.ONE,
            BigDecimal.ONE, 10, 5, BigDecimal.ZERO, BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, null, null);
    }
}
