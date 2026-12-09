package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class MetricsCollectorTest {

    private static double[] uniformTimes(int n, double step) {
        double[] times = new double[n];
        for (int i = 0; i < n; i++) {
            times[i] = i * step;
        }
        return times;
    }

    @Test
    public void shouldKeepConstantRate() {
        double[] times = uniformTimes(20, 0.25d);
        double[] amounts = new double[20];
        Arrays.fill(amounts, 1, 20, 1d);
        double[] rates = MetricsCollector.centeredRates(times, amounts, 1d);
        assertEquals(0d, rates[0], 1e-9);
        for (int i = 1; i < 20; i++) {
            // one file per 250 ms, including the clipped edges
            assertEquals(4d, rates[i], 1e-9);
        }
    }

    @Test
    public void shouldSpreadSpikeOverWindowPreservingTotal() {
        double[] times = uniformTimes(21, 0.25d);
        double[] amounts = new double[21];
        amounts[10] = 1d;
        double[] rates = MetricsCollector.centeredRates(times, amounts, 1d);
        // instead of 4 op/s within one sample, the file reads as 1 op/s over a 1 s window
        assertEquals(1d, rates[10], 1e-9);
        assertEquals(1d, rates[9], 1e-9);
        assertEquals(1d, rates[11], 1e-9);
        assertEquals(0.5d, rates[8], 1e-9);
        assertEquals(0.5d, rates[12], 1e-9);
        assertEquals(0d, rates[7], 1e-9);
        assertEquals(0d, rates[13], 1e-9);
        double total = 0d;
        for (int i = 1; i < 21; i++) {
            total += rates[i] * (times[i] - times[i - 1]);
        }
        assertEquals(1d, total, 1e-9);
    }

    @Test
    public void shouldHandleSingleWindow() {
        double[] rates = MetricsCollector.centeredRates(new double[] {0d, 0.5d}, new double[] {0d, 2d}, 1d);
        assertEquals(4d, rates[1], 1e-9);
    }

    @Test
    public void shouldBackFillContainersRunningBeforeFirstPoll() {
        List<BuildData.Metric> metrics = Arrays.asList(
            metric(null, null), metric(null, null), metric(2, 0), metric(4, 2));
        MetricsCollector.fillDockerContainers(metrics);
        assertEquals(2, metrics.get(0).getDockerContainers());
        assertEquals(0, metrics.get(0).getTestcontainersContainers());
        assertEquals(2, metrics.get(1).getDockerContainers());
        assertEquals(2, metrics.get(2).getDockerContainers());
        assertEquals(4, metrics.get(3).getDockerContainers());
        assertEquals(2, metrics.get(3).getTestcontainersContainers());
    }

    @Test
    public void shouldDropCountsWhenNoContainersSeen() {
        List<BuildData.Metric> metrics = Arrays.asList(metric(null, null), metric(0, 0), metric(0, 0));
        MetricsCollector.fillDockerContainers(metrics);
        metrics.forEach(metric -> {
            assertNull(metric.getDockerContainers());
            assertNull(metric.getTestcontainersContainers());
        });
    }

    @Test
    public void shouldKeepCountsAbsentWhenDockerNotTracked() {
        List<BuildData.Metric> metrics = Arrays.asList(metric(null, null), metric(null, null));
        MetricsCollector.fillDockerContainers(metrics);
        metrics.forEach(metric -> assertNull(metric.getDockerContainers()));
    }

    private static BuildData.Metric metric(Integer dockerContainers, Integer testcontainersContainers) {
        return new BuildData.Metric(BigDecimal.ONE, 1, BigDecimal.TEN, BigDecimal.TEN, false, BigDecimal.ONE,
            BigDecimal.ONE, 10, 5, BigDecimal.ZERO, BigDecimal.ZERO,
            BigDecimal.ZERO, BigDecimal.ZERO, dockerContainers, testcontainersContainers);
    }
}
