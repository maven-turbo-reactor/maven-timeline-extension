package com.github.seregamorph.maven.timeline;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically samples the cumulative disk I/O counters (read/write operations and bytes) of the physical disks. The
 * counters are system-wide (or container-wide), so they include the forked JVMs (tests, compilers) and any other
 * activity on the machine. The page cache absorbs most reads on a warm machine, and writes are counted when they are
 * flushed, so the numbers reflect the device activity rather than the I/O calls of the build.
 *
 * <p>Sources:
 * <ul>
 *     <li>Linux in a container (cgroup v2 namespace root): {@code /sys/fs/cgroup/io.stat}, the I/O of the container
 *     only (the host-wide {@code /proc/diskstats} would include the other containers)</li>
 *     <li>Linux: {@code /proc/diskstats}, whole physical disks only (no partitions, loop, device-mapper or md
 *     devices, which would count the same I/O twice)</li>
 *     <li>macOS: {@code ioreg -c IOBlockStorageDriver}, the "Statistics" of each block storage driver</li>
 * </ul>
 * Polling runs on its own daemon thread; the {@link MetricsCollector} converts the samples into rates.
 *
 * @author Sergey Chernov
 */
public class DiskIoCollector {

    private static final Logger LOGGER = LoggerFactory.getLogger(DiskIoCollector.class);

    private static final long LINUX_CYCLE_INTERVAL_MS = 250L;
    // a process spawn per sample, so less frequent
    private static final long MACOS_CYCLE_INTERVAL_MS = 1000L;
    private static final long PROCESS_TIMEOUT_MS = 5000L;
    private static final long SECTOR_BYTES = 512L;

    private static final Path PROC_DISKSTATS = Paths.get("/proc/diskstats");
    private static final Path PROC_SELF_CGROUP = Paths.get("/proc/self/cgroup");
    private static final Path CGROUP_IO_STAT = Paths.get("/sys/fs/cgroup/io.stat");
    private static final File NULL_FILE = new File("/dev/null");

    private static final Pattern IOREG_STATISTICS = Pattern.compile("\"Statistics\"\\s*=\\s*\\{([^}]*)}");

    interface Source {

        Counters read() throws IOException, InterruptedException;
    }

    private final String sourceName;
    private final Source source;
    private final long intervalMs;
    private final Thread worker;
    // @GuardedBy("samples")
    private final List<Sample> samples = new ArrayList<>();
    private volatile boolean active = true;

    DiskIoCollector(String sourceName, Source source, long intervalMs) {
        this.sourceName = sourceName;
        this.source = source;
        this.intervalMs = intervalMs;
        worker = new Thread(this::run, "timeline-disk-io");
        worker.setDaemon(true);
    }

    /**
     * Collector for the current OS, null if it is not supported.
     */
    @Nullable
    public static DiskIoCollector create() {
        DiskIoCollector collector = createForOs(System.getProperty("os.name", "").toLowerCase(Locale.ROOT));
        if (collector == null) {
            LOGGER.warn("Disk I/O tracking is not supported on {}", System.getProperty("os.name"));
        } else {
            LOGGER.debug("Tracking disk I/O via {}", collector.sourceName);
        }
        return collector;
    }

    @Nullable
    private static DiskIoCollector createForOs(String osName) {
        if (osName.startsWith("linux")) {
            if (isCgroupNamespaceRoot() && Files.isReadable(CGROUP_IO_STAT)) {
                return new DiskIoCollector(CGROUP_IO_STAT.toString(),
                    () -> parseCgroupIoStat(readLines(CGROUP_IO_STAT), DiskIoCollector::isPhysicalDevice),
                    LINUX_CYCLE_INTERVAL_MS);
            }
            if (Files.isReadable(PROC_DISKSTATS)) {
                return new DiskIoCollector(PROC_DISKSTATS.toString(),
                    () -> parseDiskstats(readLines(PROC_DISKSTATS), DiskIoCollector::isPhysicalDisk),
                    LINUX_CYCLE_INTERVAL_MS);
            }
            return null;
        }
        if (osName.startsWith("mac")) {
            return new DiskIoCollector("ioreg", DiskIoCollector::readIoreg, MACOS_CYCLE_INTERVAL_MS);
        }
        return null;
    }

    private void run() {
        boolean first = true;
        while (active) {
            try {
                sample();
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (first) {
                    LOGGER.warn("Disk I/O is not tracked, failed to read {}: {}", sourceName, e.toString());
                    return;
                }
                LOGGER.debug("Error while reading disk I/O counters: {}", e.toString());
            }
            first = false;
            try {
                Thread.sleep(intervalMs);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void sample() throws IOException, InterruptedException {
        long beforeNanos = System.nanoTime();
        Counters counters = source.read();
        // the reading may take a while (process spawn), so it's attributed to the middle
        long nanos = beforeNanos + (System.nanoTime() - beforeNanos) / 2;
        synchronized (samples) {
            // the final sample taken on stop may race with the worker's one
            if (samples.isEmpty() || samples.get(samples.size() - 1).nanos < nanos) {
                samples.add(new Sample(nanos, counters));
            }
        }
    }

    public void start() {
        worker.start();
    }

    /**
     * Stops polling, taking a final sample so the last window of the build is covered.
     */
    public void stop() {
        boolean tracked;
        synchronized (samples) {
            tracked = !samples.isEmpty();
        }
        active = false;
        worker.interrupt();
        if (tracked) {
            try {
                sample();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOGGER.debug("Error while reading final disk I/O counters: {}", e.toString());
            }
        }
    }

    /**
     * Samples taken so far, ordered by time.
     */
    public List<Sample> getSamples() {
        synchronized (samples) {
            return new ArrayList<>(samples);
        }
    }

    /**
     * The latest sample and the newest one at least {@code windowNanos} older (or the oldest one), null if there are
     * fewer than two samples.
     */
    @Nullable
    Sample[] getTrailingSamples(long windowNanos) {
        synchronized (samples) {
            int n = samples.size();
            if (n < 2) {
                return null;
            }
            Sample last = samples.get(n - 1);
            int i = n - 2;
            while (i > 0 && last.nanos - samples.get(i).nanos < windowNanos) {
                i--;
            }
            return new Sample[] {samples.get(i), last};
        }
    }

    /**
     * Within a cgroup namespace (a container), the process sees its own cgroup as the root {@code 0::/}. On a
     * systemd host it is never in the root cgroup.
     */
    private static boolean isCgroupNamespaceRoot() {
        try {
            for (String line : readLines(PROC_SELF_CGROUP)) {
                if (line.equals("0::/")) {
                    return true;
                }
            }
        } catch (IOException e) {
            LOGGER.debug("Failed to read {}: {}", PROC_SELF_CGROUP, e.toString());
        }
        return false;
    }

    /**
     * Whole physical disks have a backing {@code device} (unlike loop, device-mapper, md, zram), partitions are not
     * listed in {@code /sys/block} at all.
     */
    private static boolean isPhysicalDisk(String name) {
        return Files.exists(Paths.get("/sys/block", name, "device"));
    }

    private static boolean isPhysicalDevice(String majorMinor) {
        Path device = Paths.get("/sys/dev/block", majorMinor);
        return Files.exists(device.resolve("device")) && !Files.exists(device.resolve("partition"));
    }

    private static List<String> readLines(Path path) throws IOException {
        return Files.readAllLines(path, StandardCharsets.UTF_8);
    }

    /**
     * Parses {@code /proc/diskstats}: {@code major minor name reads merged sectorsRead msRead writes merged
     * sectorsWritten ...}, sectors are always 512 bytes. If no device matches {@code physicalDisk} (e.g. {@code /sys}
     * is not available), all the devices are counted.
     */
    static Counters parseDiskstats(List<String> lines, Predicate<String> physicalDisk) {
        Counters all = new Counters(0L, 0L, 0L, 0L);
        Counters physical = new Counters(0L, 0L, 0L, 0L);
        boolean anyPhysical = false;
        for (String line : lines) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length < 10) {
                continue;
            }
            Counters device = new Counters(
                Long.parseLong(columns[3]),
                Long.parseLong(columns[7]),
                Long.parseLong(columns[5]) * SECTOR_BYTES,
                Long.parseLong(columns[9]) * SECTOR_BYTES);
            all = all.plus(device);
            if (physicalDisk.test(columns[2])) {
                physical = physical.plus(device);
                anyPhysical = true;
            }
        }
        return anyPhysical ? physical : all;
    }

    /**
     * Parses the cgroup v2 {@code io.stat}: {@code major:minor rbytes=N wbytes=N rios=N wios=N dbytes=N dios=N}.
     * Like {@link #parseDiskstats}, prefers the physical devices if any.
     */
    static Counters parseCgroupIoStat(List<String> lines, Predicate<String> physicalDevice) {
        Counters all = new Counters(0L, 0L, 0L, 0L);
        Counters physical = new Counters(0L, 0L, 0L, 0L);
        boolean anyPhysical = false;
        for (String line : lines) {
            String[] columns = line.trim().split("\\s+");
            if (columns.length < 2) {
                continue;
            }
            long readOps = 0L;
            long writeOps = 0L;
            long readBytes = 0L;
            long writeBytes = 0L;
            for (int i = 1; i < columns.length; i++) {
                int eq = columns[i].indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = columns[i].substring(0, eq);
                String value = columns[i].substring(eq + 1);
                switch (key) {
                    case "rios":
                        readOps = Long.parseLong(value);
                        break;
                    case "wios":
                        writeOps = Long.parseLong(value);
                        break;
                    case "rbytes":
                        readBytes = Long.parseLong(value);
                        break;
                    case "wbytes":
                        writeBytes = Long.parseLong(value);
                        break;
                    default:
                        break;
                }
            }
            Counters device = new Counters(readOps, writeOps, readBytes, writeBytes);
            all = all.plus(device);
            if (physicalDevice.test(columns[0])) {
                physical = physical.plus(device);
                anyPhysical = true;
            }
        }
        return anyPhysical ? physical : all;
    }

    private static Counters readIoreg() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("ioreg", "-c", "IOBlockStorageDriver", "-r", "-w0", "-d1")
            // ProcessBuilder.Redirect.DISCARD is Java 9+
            .redirectError(NULL_FILE)
            .start();
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        } finally {
            if (!process.waitFor(PROCESS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        }
        if (process.isAlive()) {
            throw new IOException("ioreg timed out");
        }
        if (process.exitValue() != 0) {
            throw new IOException("ioreg exited with " + process.exitValue());
        }
        return parseIoreg(lines);
    }

    /**
     * Sums the {@code "Statistics" = {"Operations (Read)"=N,"Bytes (Read)"=N,...}} of all the block storage drivers.
     */
    static Counters parseIoreg(List<String> lines) throws IOException {
        Counters total = new Counters(0L, 0L, 0L, 0L);
        boolean found = false;
        for (String line : lines) {
            Matcher matcher = IOREG_STATISTICS.matcher(line);
            if (!matcher.find()) {
                continue;
            }
            found = true;
            long readOps = 0L;
            long writeOps = 0L;
            long readBytes = 0L;
            long writeBytes = 0L;
            for (String entry : matcher.group(1).split(",")) {
                int eq = entry.lastIndexOf('=');
                if (eq < 0) {
                    continue;
                }
                String key = entry.substring(0, eq).trim();
                String value = entry.substring(eq + 1).trim();
                switch (key) {
                    case "\"Operations (Read)\"":
                        readOps = Long.parseLong(value);
                        break;
                    case "\"Operations (Write)\"":
                        writeOps = Long.parseLong(value);
                        break;
                    case "\"Bytes (Read)\"":
                        readBytes = Long.parseLong(value);
                        break;
                    case "\"Bytes (Write)\"":
                        writeBytes = Long.parseLong(value);
                        break;
                    default:
                        break;
                }
            }
            total = total.plus(new Counters(readOps, writeOps, readBytes, writeBytes));
        }
        if (!found) {
            throw new IOException("no block storage statistics");
        }
        return total;
    }

    /**
     * Cumulative counters since the OS (or cgroup) start.
     */
    static final class Counters {

        final long readOps;
        final long writeOps;
        final long readBytes;
        final long writeBytes;

        Counters(long readOps, long writeOps, long readBytes, long writeBytes) {
            this.readOps = readOps;
            this.writeOps = writeOps;
            this.readBytes = readBytes;
            this.writeBytes = writeBytes;
        }

        Counters plus(Counters other) {
            return new Counters(readOps + other.readOps, writeOps + other.writeOps,
                readBytes + other.readBytes, writeBytes + other.writeBytes);
        }
    }

    static final class Sample {

        final long nanos;
        final Counters counters;

        Sample(long nanos, Counters counters) {
            this.nanos = nanos;
            this.counters = counters;
        }
    }
}
