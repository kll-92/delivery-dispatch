package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.grab.GrabCandidateReader.Candidate;
import com.kll.deliverydispatch.rider.geo.RiderGeoIndexService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class GrabMatcher {
    private final JdbcTemplate db;
    private final GrabService orders;
    private final GrabCandidateReader reader;
    private final RiderGeoIndexService index;

    @Value("${dispatch.grab.geo-hints:true}")
    private boolean useGeoHints = true;

    private final GrabRoundWriter writer;

    // 只需取最近的 5 个距离估算窗口，不以 GEO 名单作为通知白名单。
    // 若 GEO 少人或失效，直接查最大窗口，再按真实距离选档。
    private int suggestedWindow(GrabService.Order o) {
        if (!useGeoHints) return 5;
        try {
            var distances =
                    index.nearestDistancesKm(
                            o.lng().doubleValue(),
                            o.lat().doubleValue(),
                            3,
                            DispatchRadiusPolicy.MIN_RIDERS);
            return DispatchRadiusPolicy.first(
                    k -> (int) distances.stream().filter(d -> d <= k).count());
        } catch (DataAccessException ex) {
            log.warn("GEO 暂不可用，按取货点查询数据库，order={}", o.id());
            return 5;
        }
    }

    private List<Candidate> first(GrabService.Order o) {
        int km = suggestedWindow(o);
        var checked = reader.candidates(o, km);
        if (km < 5 && checked.size() < DispatchRadiusPolicy.MIN_RIDERS) {
            return reader.candidates(o, 5);
        }
        return checked;
    }

    public void expireDue(long id) {
        if (!writer.expire(id)) throw new IllegalStateException("订单仍被占用，稍后重试");
    }

    @Transactional(propagation = Propagation.NEVER)
    public void advance(long id, int expected) {
        var o = orders.snapshot(id);
        if (!"OPEN".equals(o.state())) return;
        var now = orders.now();
        if (!now.isBefore(o.deadline())) {
            writer.expire(id);
            return;
        }
        if (o.turn() != expected || o.next().isAfter(now)) return;
        int next = DispatchRadiusPolicy.next(o.radius());
        var all = expected == 0 ? first(o) : reader.candidates(o, next);
        int radius =
                expected == 0
                        ? DispatchRadiusPolicy.first(
                                k -> (int) all.stream().filter(c -> c.km() <= k).count())
                        : next;
        var selected = all.stream().filter(c -> c.km() <= radius).toList();
        // 只有同一轮次的成功提交能新增提醒，writer 会在行锁内复核该轮次。
        Set<Long> sent =
                expected == 0
                        ? Set.of()
                        : new HashSet<>(
                                db.queryForList(
                                        "SELECT rider_id FROM grab_notice WHERE order_id=?",
                                        Long.class,
                                        id));
        var fresh = selected.stream().filter(c -> !sent.contains(c.id())).toList();
        writer.commit(
                o,
                new GrabRoundWriter.Plan(
                        radius,
                        selected.size(),
                        fresh.stream().map(Candidate::id).toList(),
                        fresh.stream()
                                .map(Candidate::account)
                                .collect(Collectors.toUnmodifiableSet())));
    }
}
