package com.github.seregamorph.maven.timeline;

import com.sun.management.OperatingSystemMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * @author Sergey Chernov
 */
public class MetricsCollector {

    private static final Logger LOGGER = LoggerFactory.getLogger(MetricsCollector.class);

    private static final long CYCLE_INTERVAL_MS = 250L;

    /**
     * Resolver I/O rates are averaged over this window (centered in the final report, trailing in the live one), as
     * a single file completed within one 250 ms sample would otherwise read as a sharp 4 op/s spike.
     */
    static final double RESOLVER_WINDOW_SECONDS = 1.0d;

    private final AtomicInteger activeTasks = new AtomicInteger(0);
    private final List<BuildData.Metric> metrics = new ArrayList<>();

    /*
    TODO
    getClassLoadingMXBean
     */
    private final MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
    private final ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
    private final List<GarbageCollectorMXBean> garbageCollectorMXBean = ManagementFactory.getGarbageCollectorMXBeans();
    private final OperatingSystemMXBean operatingSystemMXBean =
        (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    private final ResolverIoStats resolverIoStats;
    @Nullable
    private final DockerContainersCollector dockerContainersCollector;
    @Nullable
    private final DiskIoCollector diskIoCollector;
    /**
     * Receives every sample right after it is scraped (live report), null if not needed.
     */
    @Nullable
    private final Consumer<BuildData.Metric> listener;

    private final long startNanos;
    private final Thread worker;

    // @GuardedBy("metrics")
    private boolean active = true;

    // @GuardedBy("metrics")
    private Long gcCount = null;

    // last valid CPU readings, carried forward whenever the bean reports a negative
    // @GuardedBy("metrics")
    private double lastSystemCpuLoad = 0d;

    // number of transfers already accounted in the live resolver rates
    // @GuardedBy("metrics")
    private int liveTransfersSeen = 0;
    // @GuardedBy("metrics")
    private double liveLastT = 0d;
    // recent raw live bins {duration, downloadBytes, uploadBytes, downloadOps, uploadOps} covering the trailing window
    // @GuardedBy("metrics")
    private final ArrayDeque<double[]> liveBins = new ArrayDeque<>();

    public MetricsCollector(
        ResolverIoStats resolverIoStats,
        @Nullable DockerContainersCollector dockerContainersCollector,
        long startNanos
    ) {
        this(resolverIoStats, dockerContainersCollector, null, null, startNanos);
    }

    public MetricsCollector(
        ResolverIoStats resolverIoStats,
        @Nullable DockerContainersCollector dockerContainersCollector,
        @Nullable DiskIoCollector diskIoCollector,
        @Nullable Consumer<BuildData.Metric> listener,
        long startNanos
    ) {
        this.startNanos = startNanos;
        this.resolverIoStats = resolverIoStats;
        this.dockerContainersCollector = dockerContainersCollector;
        this.diskIoCollector = diskIoCollector;
        this.listener = listener;
        // first metric
        BuildData.Metric firstMetric;
        LOGGER.debug("Scraping first metric");
        synchronized (metrics) {
            firstMetric = scrapeMetrics();
            notifyListener(firstMetric);
        }
        worker = new Thread(() -> {
            synchronized (metrics) {
                metrics.add(firstMetric);
                while (active) {
                    try {
                        metrics.wait(CYCLE_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (active) {
                        LOGGER.debug("Scraping {} metric", metrics.size());
                        try {
                            BuildData.Metric metric = scrapeMetrics();
                            metrics.add(metric);
                            notifyListener(metric);
                        } catch (Throwable e) {
                            LOGGER.warn("Error while adding metric: {}", e.toString());
                        }
                    } else {
                        LOGGER.debug("Exit adding metric");
                    }
                }
            }
        }, "timeline-metrics");
        worker.setDaemon(true);
    }

    /**
     * Passes the sample to the listener with approximate resolver rates: the transfers completed within the trailing
     * {@link #RESOLVER_WINDOW_SECONDS} window, divided by its length. The final report spreads them over the transfer
     * intervals and uses a centered window instead (see {@link #fillResolverRates}), overwriting these values.
     */
    private void notifyListener(BuildData.Metric metric) {
        if (listener == null) {
            return;
        }
        try {
            double t = metric.getT().doubleValue();
            double windowSeconds = t - liveLastT;
            liveLastT = t;
            List<ResolverIoStats.Transfer> transfers = resolverIoStats.getTransfersSince(liveTransfersSeen);
            liveTransfersSeen += transfers.size();
            double downloadBytes = 0d;
            double uploadBytes = 0d;
            int downloadOps = 0;
            int uploadOps = 0;
            for (ResolverIoStats.Transfer transfer : transfers) {
                if (transfer.upload) {
                    uploadBytes += transfer.bytes;
                    uploadOps++;
                } else {
                    downloadBytes += transfer.bytes;
                    downloadOps++;
                }
            }
            if (windowSeconds > 0d) {
                liveBins.addLast(new double[] {windowSeconds, downloadBytes, uploadBytes, downloadOps, uploadOps});
            }
            double[] sum = new double[5];
            for (double[] bin : liveBins) {
                for (int k = 0; k < sum.length; k++) {
                    sum[k] += bin[k];
                }
            }
            // keep just enough bins to cover the trailing window
            while (liveBins.size() > 1 && sum[0] - liveBins.peekFirst()[0] >= RESOLVER_WINDOW_SECONDS) {
                double[] head = liveBins.removeFirst();
                for (int k = 0; k < sum.length; k++) {
                    sum[k] -= head[k];
                }
            }
            metric.setResolverDownload(megabytesPerSecond(sum[1], sum[0]));
            metric.setResolverUpload(megabytesPerSecond(sum[2], sum[0]));
            metric.setResolverDownloadOps(perSecond(sum[3], sum[0]));
            metric.setResolverUploadOps(perSecond(sum[4], sum[0]));
            setLiveDiskIo(metric);
            listener.accept(metric);
        } catch (RuntimeException e) {
            LOGGER.debug("Error while publishing metric: {}", e.toString());
        }
    }

    /**
     * Approximate live disk I/O rates: the counter deltas over the trailing {@link #RESOLVER_WINDOW_SECONDS} window
     * of disk samples. Left absent until there are two samples. The final report recomputes them (see
     * {@link #fillDiskIo}).
     */
    private void setLiveDiskIo(BuildData.Metric metric) {
        if (diskIoCollector == null) {
            return;
        }
        DiskIoCollector.Sample[] trailing = diskIoCollector.getTrailingSamples(
            (long) (RESOLVER_WINDOW_SECONDS * 1_000_000_000L));
        if (trailing == null) {
            return;
        }
        double seconds = (trailing[1].nanos - trailing[0].nanos) / 1e9d;
        DiskIoCollector.Counters from = trailing[0].counters;
        DiskIoCollector.Counters to = trailing[1].counters;
        metric.setDiskIo(
            megabytesPerSecond(delta(from.readBytes, to.readBytes), seconds),
            megabytesPerSecond(delta(from.writeBytes, to.writeBytes), seconds),
            perSecond(delta(from.readOps, to.readOps), seconds),
            perSecond(delta(from.writeOps, to.writeOps), seconds));
    }

    /**
     * Counters may go down, e.g. if a disk (image) is detached.
     */
    private static long delta(long from, long to) {
        return Math.max(0L, to - from);
    }

    /**
     * Fills the disk read/write MB/s and op/s of each metric sample from the cumulative disk counter samples taken
     * at {@code sampleTimes} (seconds since build start, ascending). The counter delta between two consecutive disk
     * samples is spread uniformly over their interval (the disk is polled at its own pace, up to once a second), then
     * averaged over a centered {@link #RESOLVER_WINDOW_SECONDS} window like the resolver rates. Left absent with fewer
     * than two disk samples (not tracked or the counters are not available).
     */
    static void fillDiskIo(List<BuildData.Metric> metrics, double[] sampleTimes, DiskIoCollector.Counters[] counters) {
        int n = metrics.size();
        if (sampleTimes.length < 2 || n == 0) {
            return;
        }
        double[] times = new double[n];
        for (int i = 0; i < n; i++) {
            times[i] = metrics.get(i).getT().doubleValue();
        }
        double[] readBytes = new double[n];
        double[] writeBytes = new double[n];
        double[] readOps = new double[n];
        double[] writeOps = new double[n];
        for (int k = 1; k < sampleTimes.length; k++) {
            double start = sampleTimes[k - 1];
            double finish = sampleTimes[k];
            DiskIoCollector.Counters from = counters[k - 1];
            DiskIoCollector.Counters to = counters[k];
            distribute(times, readBytes, start, finish, delta(from.readBytes, to.readBytes));
            distribute(times, writeBytes, start, finish, delta(from.writeBytes, to.writeBytes));
            distribute(times, readOps, start, finish, delta(from.readOps, to.readOps));
            distribute(times, writeOps, start, finish, delta(from.writeOps, to.writeOps));
        }
        double[] readRates = centeredRates(times, readBytes, RESOLVER_WINDOW_SECONDS);
        double[] writeRates = centeredRates(times, writeBytes, RESOLVER_WINDOW_SECONDS);
        double[] readOpsRates = centeredRates(times, readOps, RESOLVER_WINDOW_SECONDS);
        double[] writeOpsRates = centeredRates(times, writeOps, RESOLVER_WINDOW_SECONDS);
        for (int i = 0; i < n; i++) {
            // the rates are already per second
            metrics.get(i).setDiskIo(
                megabytesPerSecond(readRates[i], 1d),
                megabytesPerSecond(writeRates[i], 1d),
                perSecond(readOpsRates[i], 1d),
                perSecond(writeOpsRates[i], 1d));
        }
    }

    private void fillDiskIo(List<BuildData.Metric> metrics) {
        if (diskIoCollector == null) {
            return;
        }
        diskIoCollector.stop();
        List<DiskIoCollector.Sample> samples = diskIoCollector.getSamples();
        double[] sampleTimes = new double[samples.size()];
        DiskIoCollector.Counters[] counters = new DiskIoCollector.Counters[samples.size()];
        for (int k = 0; k < samples.size(); k++) {
            sampleTimes[k] = (samples.get(k).nanos - startNanos) / 1e9d;
            counters[k] = samples.get(k).counters;
        }
        // live values are overwritten, or cleared if the counters turned out not to be available
        metrics.forEach(metric -> metric.setDiskIo(null, null, null, null));
        fillDiskIo(metrics, sampleTimes, counters);
    }

    private BuildData.Metric scrapeMetrics() {
        long nowNanos = System.nanoTime();
        // getThreadCount() already includes the daemon ones, so daemonThreads <= totalThreads
        // (the two readings are not atomic, but they are only rendered, never subtracted)
        int daemonThreads = threadMXBean.getDaemonThreadCount();
        // there is a race condition of scraping getDaemonThreadCount / threadCount
        int totalThreads = Math.max(threadMXBean.getThreadCount(), daemonThreads);
        long heapUsedBytes = memoryMXBean.getHeapMemoryUsage().getUsed();
        long heapCommittedBytes = memoryMXBean.getHeapMemoryUsage().getCommitted();
        double processCpuLoad = operatingSystemMXBean.getProcessCpuLoad();
        if (Double.isNaN(processCpuLoad)) {
            processCpuLoad = 0d;
        }
        // Hint: the javadoc specifies possible negative value if it's not available,
        // but in practice it can be either 0.0d or NaN, this happened at least with Corretto
        double systemCpuLoad = operatingSystemMXBean.getSystemCpuLoad();
        systemCpuLoad = lastSystemCpuLoad = Double.isNaN(systemCpuLoad) || systemCpuLoad <= 0.0d
            ? lastSystemCpuLoad : systemCpuLoad;
        // there is a race condition between processCpuLoad and systemCpuLoad scrape, but normally
        // the systemCpuLoad should be never less than processCpuLoad
        systemCpuLoad = Math.max(systemCpuLoad, processCpuLoad);
        long gcCount = garbageCollectorMXBean.stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
        boolean gc = this.gcCount != null && this.gcCount < gcCount;
        this.gcCount = gcCount;
        // the docker poller is slower than this cycle, so the latest counts are carried forward
        DockerContainersCollector.Snapshot docker = dockerContainersCollector == null
            ? null : dockerContainersCollector.getSnapshot();
        // resolver I/O rates are filled in as a post-processing step (see fillResolverRates),
        // since a transfer's throughput must be spread across the sampling windows it spans -
        // including ones already emitted before the transfer completed
        return new BuildData.Metric(
            fromStart(nowNanos),
            activeTasks.get(),
            megabytes(heapUsedBytes),
            megabytes(heapCommittedBytes),
            gc,
            cpuPercent(processCpuLoad),
            cpuPercent(systemCpuLoad),
            totalThreads,
            daemonThreads,
            BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP),
            BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP),
            BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
            BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP),
            docker == null ? null : docker.total,
            docker == null ? null : docker.testcontainers
        );
    }

    public List<BuildData.Metric> getMetrics() {
        synchronized (metrics) {
            active = false;
            List<BuildData.Metric> result = new ArrayList<>(metrics);
            BuildData.Metric lastMetric = scrapeMetrics();
            result.add(lastMetric);

            // shift "gc" one metric left as we register this after,
            // but visually it's more reasonable to be shown as before
            BuildData.Metric prevMetric = null;
            for (BuildData.Metric metric : result) {
                if (prevMetric != null) {
                    prevMetric.setGc(metric.isGc());
                }
                prevMetric = metric;
            }
            lastMetric.setGc(false);

            fillResolverRates(result, resolverIoStats.getTransfers());

            if (dockerContainersCollector != null) {
                dockerContainersCollector.stop();
            }
            fillDockerContainers(result);

            fillDiskIo(result);

            metrics.notify();
            return result;
        }
    }

    /**
     * The first docker poll completes only after the first metrics are scraped, so the leading samples have no
     * counts. Containers seen by that poll were most likely running before the build started, so its counts are
     * back-filled rather than letting the chart start from zero. If no container was seen at all, the counts are
     * dropped so the report hides the docker chart.
     */
    static void fillDockerContainers(List<BuildData.Metric> metrics) {
        BuildData.Metric firstPolled = metrics.stream()
            .filter(metric -> metric.getDockerContainers() != null)
            .findFirst()
            .orElse(null);
        boolean anyContainers = metrics.stream().anyMatch(metric ->
            metric.getDockerContainers() != null && metric.getDockerContainers() > 0);
        for (BuildData.Metric metric : metrics) {
            if (!anyContainers) {
                metric.setDockerContainers(null, null);
            } else if (metric == firstPolled) {
                break;
            } else {
                metric.setDockerContainers(firstPolled.getDockerContainers(),
                    firstPolled.getTestcontainersContainers());
            }
        }
    }

    /**
     * Fills the resolver download/upload MB/s of each metric sample by spreading every
     * recorded transfer's bytes uniformly across its {@code [start, finish]} interval. A
     * sample at time {@code t[i]} covers the window {@code (t[i-1], t[i]]}; a transfer
     * contributes to that window in proportion to how much of its duration overlaps it, so
     * a long download reads as a sustained plateau at its average throughput rather than a
     * single momentary spike in the window where it completed.
     *
     * <p>Also fills the download/upload op/s: the number of files whose transfer completed
     * in each window, divided by the window length.
     *
     * <p>The per-sample amounts are then averaged over a centered {@link #RESOLVER_WINDOW_SECONDS}
     * window (see {@link #centeredRates}), so the charts don't jump between adjacent samples.
     */
    private void fillResolverRates(List<BuildData.Metric> metrics, List<ResolverIoStats.Transfer> transfers) {
        int n = metrics.size();
        // window boundaries in seconds since build start (t[0] is the first sample)
        double[] times = new double[n];
        for (int i = 0; i < n; i++) {
            times[i] = metrics.get(i).getT().doubleValue();
        }
        double[] downloadBytes = new double[n];
        double[] uploadBytes = new double[n];
        double[] downloadOps = new double[n];
        double[] uploadOps = new double[n];
        for (ResolverIoStats.Transfer transfer : transfers) {
            double start = fromStart(transfer.startNanos).doubleValue();
            double finish = fromStart(transfer.finishNanos).doubleValue();
            double[] bucket = transfer.upload ? uploadBytes : downloadBytes;
            distribute(times, bucket, start, finish, transfer.bytes);
            // a file counts once, in the window where its transfer completed
            distribute(times, transfer.upload ? uploadOps : downloadOps, finish, finish, 1L);
        }
        double[] downloadRates = centeredRates(times, downloadBytes, RESOLVER_WINDOW_SECONDS);
        double[] uploadRates = centeredRates(times, uploadBytes, RESOLVER_WINDOW_SECONDS);
        double[] downloadOpsRates = centeredRates(times, downloadOps, RESOLVER_WINDOW_SECONDS);
        double[] uploadOpsRates = centeredRates(times, uploadOps, RESOLVER_WINDOW_SECONDS);
        for (int i = 0; i < n; i++) {
            // the rates are already per second
            metrics.get(i).setResolverDownload(megabytesPerSecond(downloadRates[i], 1d));
            metrics.get(i).setResolverUpload(megabytesPerSecond(uploadRates[i], 1d));
            metrics.get(i).setResolverDownloadOps(perSecond(downloadOpsRates[i], 1d));
            metrics.get(i).setResolverUploadOps(perSecond(uploadOpsRates[i], 1d));
        }
    }

    /**
     * Converts the per-sample {@code amounts} accumulated in the windows {@code (times[i-1], times[i]]} into rates
     * per second averaged over a window of {@code windowSeconds} centered on each sample window. Every amount is
     * assumed to be spread uniformly within its own window, so a neighbor contributes in proportion to its overlap
     * with the averaging window. Near the build edges the averaging window is clipped, and the sum is divided by the
     * covered duration rather than the full window, so the edges are not diluted. The first sample has no window
     * and gets a zero rate.
     */
    static double[] centeredRates(double[] times, double[] amounts, double windowSeconds) {
        int n = times.length;
        double[] rates = new double[n];
        double half = windowSeconds / 2d;
        for (int i = 1; i < n; i++) {
            double center = (times[i - 1] + times[i]) / 2d;
            double from = center - half;
            double to = center + half;
            int lo = i;
            while (lo > 1 && times[lo - 1] > from) {
                lo--;
            }
            double amount = 0d;
            double covered = 0d;
            for (int j = lo; j < n && times[j - 1] < to; j++) {
                double length = times[j] - times[j - 1];
                double overlap = Math.min(to, times[j]) - Math.max(from, times[j - 1]);
                if (length > 0d && overlap > 0d) {
                    amount += amounts[j] * overlap / length;
                    covered += overlap;
                }
            }
            rates[i] = covered > 0d ? amount / covered : 0d;
        }
        return rates;
    }

    /**
     * Distributes {@code bytes} transferred over {@code [start, finish]} into the sample
     * windows {@code (times[i-1], times[i]]}, proportionally to the overlap of each window
     * with the transfer interval.
     */
    private static void distribute(double[] times, double[] bucket, double start, double finish, long bytes) {
        int n = times.length;
        double duration = finish - start;
        if (duration <= 1e-6) {
            // instantaneous (or missing start): attribute everything to the window containing finish
            for (int i = 1; i < n; i++) {
                if (finish <= times[i] || i == n - 1) {
                    bucket[i] += bytes;
                    return;
                }
            }
            return;
        }
        double bytesPerSecond = bytes / duration;
        for (int i = 1; i < n; i++) {
            double overlap = Math.min(finish, times[i]) - Math.max(start, times[i - 1]);
            if (overlap > 0d) {
                bucket[i] += bytesPerSecond * overlap;
            }
        }
    }

    private BigDecimal fromStart(long timeNanos) {
        long durationNanos = timeNanos - startNanos;
        return TimeFormatUtils.nanosToSeconds(durationNanos);
    }

    private static BigDecimal megabytes(long bytes) {
        return BigDecimal.valueOf(bytes / 1024 / 1024);
    }

    private static BigDecimal megabytesPerSecond(double bytes, double seconds) {
        if (bytes <= 0d || seconds <= 0d) {
            return BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP);
        }
        double megabytesPerSecond = bytes / (1024d * 1024d) / seconds;
        return BigDecimal.valueOf(megabytesPerSecond).setScale(3, RoundingMode.HALF_UP);
    }

    private static BigDecimal perSecond(double count, double seconds) {
        if (count <= 0d || seconds <= 0d) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.valueOf(count / seconds).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal cpuPercent(double cpuLoad) {
        double percent = cpuLoad < 0 ? 0d : cpuLoad * 100d;
        return BigDecimal.valueOf(percent).setScale(3, RoundingMode.HALF_UP);
    }

    public void start() {
        worker.start();
    }

    public void incActiveTasks() {
        activeTasks.incrementAndGet();
    }

    public void decActiveTasks() {
        activeTasks.decrementAndGet();
    }
}
