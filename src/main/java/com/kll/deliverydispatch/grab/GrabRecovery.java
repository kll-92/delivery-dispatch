package com.kll.deliverydispatch.grab;

import io.micrometer.core.instrument.MeterRegistry;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@Slf4j
@RequiredArgsConstructor
public class GrabRecovery {
    private static final int LIMIT = 100;
    private final JdbcTemplate db;
    private final GrabMatcher matcher;
    private final GrabRoundWriter writer;

    @org.springframework.beans.factory.annotation.Value("${dispatch.grab.expiry-batches:4}")
    private int expiryBatches = 4;
    private final MeterRegistry metrics;

    @Scheduled(fixedDelayString = "${dispatch.grab.scan-ms:1000}")
    public void expireDue() {
        scan("deadline", Math.clamp(expiryBatches, 1, 10));
    }

    @Scheduled(fixedDelayString = "${dispatch.grab.scan-ms:1000}")
    public void matchDue() {
        scan("next_at", 1);
    }

    private void scan(String field, int batches) {
        metrics.timer("dispatch.grab.scan.duration", "field", field)
                .record(() -> process(field, batches));
    }

    private void process(String field, int batches) {
        // 一次读取有界任务列表。同一扫描内，失败或锁冲突的任务不会反复占用名额。
        boolean expiry = field.equals("deadline");
        int limit = LIMIT * batches;
        var due = db.queryForList(
                "SELECT id,turn,TIMESTAMPDIFF(MICROSECOND," + field
                        + ",UTC_TIMESTAMP(6)) lag_us FROM grab_order WHERE state='OPEN' AND "
                        + field + "<=UTC_TIMESTAMP(6)"
                        + (expiry ? "" : " AND deadline>UTC_TIMESTAMP(6)")
                        + " ORDER BY " + field + ",id LIMIT " + (limit + 1));
        if (due.isEmpty()) return;
        if (due.size() > LIMIT)
            metrics.counter("dispatch.grab.scan.backlog", "field", field).increment();
        if (due.size() > limit)
            metrics.counter("dispatch.grab.scan.overflow", "field", field).increment();
        long lag = ((Number) due.getFirst().get("lag_us")).longValue();
        metrics.timer("dispatch.grab.scan.oldest", "field", field)
                .record(lag, TimeUnit.MICROSECONDS);
        for (var row : due.subList(0, Math.min(limit, due.size()))) {
            try {
                long id = (Long) row.get("id");
                if (expiry) {
                    if (!writer.expire(id))
                        metrics.counter("dispatch.grab.scan.skipped", "field", field).increment();
                } else {
                    matcher.advance(id, (Integer) row.get("turn"));
                }
            } catch (RuntimeException e) {
                metrics.counter("dispatch.grab.scan.errors", "field", field).increment();
                log.error("调度失败，下轮重试 {}", row, e);
            }
        }
    }
}
