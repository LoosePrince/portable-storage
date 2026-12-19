package com.portablestorage.testing;

import com.google.gson.JsonObject;

/** Fixed-size latency samples. Percentiles round up to the nearest 0.1 ms. */
final class TrialMetrics {
    private static final long UNIT_NS = 100_000;
    private final int[] bins = new int[10_001];
    private long count, max;

    void add(long nanos) {
        bins[(int) Math.min(bins.length - 1, (nanos + UNIT_NS - 1) / UNIT_NS)]++;
        count++;
        max = Math.max(max, nanos);
    }

    long count() { return count; }

    JsonObject json() {
        var result = new JsonObject();
        result.addProperty("samples", count);
        if (count > 0) {
            result.addProperty("p50Ms", percentile(50));
            result.addProperty("p95Ms", percentile(95));
            result.addProperty("p99Ms", percentile(99));
            result.addProperty("maxMs", max / 1e6);
        }
        return result;
    }

    private double percentile(int percent) {
        long target = (count * percent + 99) / 100, seen = 0;
        for (int bin = 0; bin < bins.length; bin++) {
            seen += bins[bin];
            if (seen >= target) return bin == bins.length - 1 ? max / 1e6 : bin / 10.0;
        }
        throw new IllegalStateException("Missing latency sample");
    }
}
