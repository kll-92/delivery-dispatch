package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.rider.RiderCapacity;
import com.kll.deliverydispatch.rider.location.RiderLocationPolicy;

import lombok.RequiredArgsConstructor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class GrabCandidateReader {
    private final JdbcTemplate db;
    private final RiderLocationPolicy location;
    private static final int PAGE_SIZE = 256;

    record Candidate(long id, long account, double km) {}

    private record Position(long id, long account, BigDecimal lng, BigDecimal lat) {}

    // 纯读事务内固定位置快照和定位有效期基准，避免翻页时骑手移动造成遗漏或重复。
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Candidate> candidates(GrabService.Order o, int km) {
        var now = db.queryForObject("SELECT UTC_TIMESTAMP(6)", java.time.LocalDateTime.class);
        List<Candidate> found = new ArrayList<>();
        // 最大绝对纬度处的经度窗口更宽，确保粗筛不会丢掉圆内的骑手。
        double delta = km / 110.0;
        double lat = o.lat().doubleValue(), lng = o.lng().doubleValue();
        double lonDelta = delta / Math.cos(Math.toRadians(Math.abs(lat) + delta));
        boolean wraps = Math.abs(lng) + lonDelta >= 180;
        double west = wraps ? -180 : lng - lonDelta;
        double east = wraps ? 180 : lng + lonDelta;
        Position cursor = new Position(0, 0, BigDecimal.valueOf(-181), BigDecimal.valueOf(-90));
        while (true) {
            var batch =
                    db.query(
                            """
                            SELECT r.id,r.account_id,r.longitude,r.latitude FROM rider r JOIN app_account a ON a.id=r.account_id
                            WHERE a.enabled=1 AND a.role='RIDER' AND r.status=1 AND r.current_order_count>=0 AND r.current_order_count<?
                            AND r.last_location_at>? AND r.last_location_at<=?
                            AND r.latitude BETWEEN ? AND ? AND r.longitude BETWEEN ? AND ?
                            AND ABS(r.latitude)<=85.05112878
                            AND (r.latitude,r.longitude,r.id)>(?,?,?)
                            ORDER BY r.latitude,r.longitude,r.id LIMIT ?
                            """,
                            (r, n) ->
                                    new Position(
                                            r.getLong(1),
                                            r.getLong(2),
                                            r.getBigDecimal(3),
                                            r.getBigDecimal(4)),
                            RiderCapacity.MAX_CONCURRENT_ORDERS,
                            now.minusSeconds(location.ttlSeconds()),
                            now,
                            Math.max(lat - delta, cursor.lat().doubleValue()),
                            lat + delta,
                            west,
                            east,
                            cursor.lat(),
                            cursor.lng(),
                            cursor.id(),
                            PAGE_SIZE);
            for (Position r : batch) {
                double distance = location.distanceKm(o.lng(), o.lat(), r.lng(), r.lat());
                if (distance <= km) found.add(new Candidate(r.id(), r.account(), distance));
            }
            if (batch.size() < PAGE_SIZE) return found;
            cursor = batch.getLast();
        }
    }
}
