package com.demo.hopsettle.metrics;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory counters of bridge-upload outcomes (SETTLED / DUPLICATE_DROPPED / INVALID).
 *
 * Duplicates and invalid packets never reach the ledger, so without these counters
 * the dashboard would have no way to show how many were stopped. Recorded at the
 * HTTP layer; the ingestion pipeline itself is untouched.
 *
 * In production this would be a Micrometer counter exported to Prometheus.
 */
@Component
public class IngestMetrics {

    private final Map<String, AtomicLong> outcomes = new ConcurrentHashMap<>();

    public void record(String outcome) {
        outcomes.computeIfAbsent(outcome, k -> new AtomicLong()).incrementAndGet();
    }

    public long get(String outcome) {
        AtomicLong v = outcomes.get(outcome);
        return v == null ? 0 : v.get();
    }

    public Map<String, Long> snapshot() {
        Map<String, Long> m = new LinkedHashMap<>();
        for (String k : new String[]{"SETTLED", "DUPLICATE_DROPPED", "INVALID", "REJECTED"}) {
            m.put(k, get(k));
        }
        return m;
    }

    public void clear() {
        outcomes.clear();
    }
}
