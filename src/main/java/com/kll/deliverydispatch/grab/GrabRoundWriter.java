package com.kll.deliverydispatch.grab;

import lombok.RequiredArgsConstructor;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/** Only the final state transition and its notification records take the order lock. */
@Service
@RequiredArgsConstructor
public class GrabRoundWriter {
    private final JdbcTemplate db;
    private final GrabService orders;
    private final ApplicationEventPublisher events;

    record Plan(int radius, int eligible, List<Long> riderIds, Set<Long> accounts) {}

    record Alerts(long order, Set<Long> accounts) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean expire(long id) {
        // 仅后台超时补偿允许跳过占用行。前台抢单与取消仍然等待锁并复核状态。
        var locked = orders.tryLockForExpiry(id);
        if (locked.isEmpty()) return false;
        var order = locked.get();
        if ("OPEN".equals(order.state()) && !orders.now().isBefore(order.deadline())) {
            orders.cancel(order, "无人接单超时");
        }
        return true;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void commit(GrabService.Order snapshot, Plan plan) {
        var current = orders.lock(snapshot.id());
        if (!"OPEN".equals(current.state())) return;
        var now = orders.now(); // 锁等待期间可能已截止。先处理过期，再判断快照。
        if (!now.isBefore(current.deadline())) {
            orders.cancel(current, "无人接单超时");
            return;
        }
        // 包含取货点、半径、轮次、next_at 和原截止时间。并发任务只能提交一份。
        if (!current.equals(snapshot) || current.next().isAfter(now)) return;
        int updated =
                db.update(
                        """
                        UPDATE grab_order SET radius_km=?,turn=turn+1,next_at=UTC_TIMESTAMP(6)+INTERVAL 30 SECOND
                        WHERE id=? AND turn=? AND state='OPEN' AND deadline>UTC_TIMESTAMP(6)
                        """,
                        plan.radius(),
                        current.id(),
                        current.turn());
        if (updated == 0) {
            orders.cancel(current, "无人接单超时");
            return;
        }

        int turn = current.turn() + 1;
        db.update(
                "INSERT INTO grab_round(order_id,turn,radius_km,eligible) VALUES(?,?,?,?)",
                current.id(),
                turn,
                plan.radius(),
                plan.eligible());
        orders.scheduleWakeup(current.id(), false);
        if (plan.riderIds().isEmpty()) return;
        // 使用参数化多行 INSERT，避免未开启 rewriteBatchedStatements 时逐条往返。
        for (int start = 0; start < plan.riderIds().size(); start += 200) {
            var batch =
                    plan.riderIds().subList(start, Math.min(start + 200, plan.riderIds().size()));
            String values = String.join(",", Collections.nCopies(batch.size(), "(?,?,?)"));
            db.update(
                    "INSERT INTO grab_notice(order_id,rider_id,turn) VALUES " + values,
                    ps -> {
                        int slot = 1;
                        for (long rider : batch) {
                            ps.setLong(slot++, current.id());
                            ps.setLong(slot++, rider);
                            ps.setInt(slot++, turn);
                        }
                    });
        }
        events.publishEvent(new Alerts(current.id(), plan.accounts()));
    }
}
