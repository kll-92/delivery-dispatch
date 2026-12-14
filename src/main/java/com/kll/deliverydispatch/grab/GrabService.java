package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.common.exception.ConflictException;
import com.kll.deliverydispatch.common.trace.TraceContext;
import com.kll.deliverydispatch.rider.RiderCapacity;
import com.kll.deliverydispatch.rider.entity.Rider;
import com.kll.deliverydispatch.rider.location.RiderLocationPolicy;
import com.kll.deliverydispatch.rider.mapper.RiderMapper;
import com.kll.deliverydispatch.rider.service.RiderService;
import com.kll.deliverydispatch.security.AccountPrincipal;

import jakarta.validation.constraints.*;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional(isolation = Isolation.READ_COMMITTED)
public class GrabService {
    private final JdbcTemplate db;
    private final RiderMapper riders;
    private final RiderService index;
    private final RiderLocationPolicy location;
    private final ApplicationEventPublisher events;

    @Value("${dispatch.grab.accept-new:true}")
    private boolean acceptNew;

    @Value("${dispatch.grab.mq-timers:false}")
    private boolean mqTimers;

    void scheduleWakeup(long id, boolean expiry) {
        if (!mqTimers) return;
        db.update("""
                INSERT INTO dispatch_outbox(order_id,event_type,trace_id,deliver_at)
                SELECT id,IF(?, 'V2:expire:0', CONCAT('V2:expand:', turn)),?,
                       IF(?,deadline,next_at)
                FROM grab_order WHERE id=? AND state='OPEN' AND (? OR next_at<deadline)
                """, expiry, Optional.ofNullable(TraceContext.current()).orElseGet(TraceContext::newTraceId),
                expiry, id, expiry);
    }

    public record Form(
            @Positive long merchantId,
            @NotBlank @Size(max = 64) String recipient,
            @Pattern(regexp = "[0-9+ -]{6,20}") @NotBlank String phone,
            @NotBlank @Size(max = 255) String address,
            @NotBlank @Size(max = 64) String requestKey) {}

    record Order(
            long id,
            long customer,
            long merchant,
            Long rider,
            String state,
            BigDecimal lng,
            BigDecimal lat,
            int radius,
            LocalDateTime deadline,
            int turn,
            LocalDateTime next) {}

    record Changed(long order, Long rider, String type) {}

    LocalDateTime now() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Order snapshot(long id) {
        return loadOrder(id, "");
    }

    Order lock(long id) {
        return loadOrder(id, " FOR UPDATE");
    }

    private Order loadOrder(long id, String lockClause) {
        return findOrder(id, lockClause)
                .orElseThrow(() -> new IllegalArgumentException("订单不存在"));
    }

    Optional<Order> tryLockForExpiry(long id) {
        return findOrder(id, " FOR UPDATE SKIP LOCKED");
    }

    private Optional<Order> findOrder(long id, String lockClause) {
        return db
                .query(
                        "SELECT * FROM grab_order WHERE id=?" + lockClause,
                        (r, n) ->
                                new Order(
                                        id,
                                        r.getLong("customer_id"),
                                        r.getLong("merchant_id"),
                                        r.getObject("rider_id", Long.class),
                                        r.getString("state"),
                                        r.getBigDecimal("lng"),
                                        r.getBigDecimal("lat"),
                                        r.getInt("radius_km"),
                                        r.getObject("deadline", LocalDateTime.class),
                                        r.getInt("turn"),
                                        r.getObject("next_at", LocalDateTime.class)),
                        id)
                .stream()
                .findFirst();
    }

    void emit(Order o, Long rider, String action) {
        String type = "V2:" + action + ":" + o.turn();
        db.update(
                "INSERT INTO dispatch_outbox(order_id,event_type,trace_id) VALUES(?,?,?)",
                o.id(),
                type,
                Optional.ofNullable(TraceContext.current()).orElseGet(TraceContext::newTraceId));
        events.publishEvent(new Changed(o.id(), rider, type));
    }

    public long create(long customer, Form f) {
        var ids =
                db.queryForList(
                        "SELECT id FROM grab_order WHERE customer_id=? AND request_key=?",
                        Long.class,
                        customer,
                        f.requestKey());
        if (!ids.isEmpty()) return ids.getFirst();
        require(acceptNew, "暂停新订单");
        db.update(
                """
                INSERT INTO grab_order(customer_id,request_key,merchant_id,shop,pickup,lng,lat,recipient,phone,address)
                SELECT ?,?,m.id,m.name,m.address,m.longitude,m.latitude,?,?,? FROM merchant m
                JOIN app_account a ON a.id=m.account_id WHERE m.id=? AND m.enabled=1 AND a.enabled=1
                ON DUPLICATE KEY UPDATE id=grab_order.id
                """,
                customer,
                f.requestKey(),
                f.recipient(),
                f.phone(),
                f.address(),
                f.merchantId());
        return db
                .queryForList(
                        "SELECT id FROM grab_order WHERE customer_id=? AND request_key=?",
                        Long.class,
                        customer,
                        f.requestKey())
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("门店不可用"));
    }

    Rider rider(long account) {
        Rider r = riders.selectByAccountId(account);
        if (r == null) throw new AccessDeniedException("未绑定骑手");
        return r;
    }

    public void accept(long account, long id) {
        Rider r = riders.selectByIdForUpdate(rider(account).getId());
        access(r != null && Objects.equals(r.getAccountId(), account));
        Order o = lock(id);
        access(
                !db.queryForList(
                                "SELECT id FROM app_account WHERE id=? AND role='RIDER' AND"
                                        + " enabled=1 FOR SHARE",
                                account)
                        .isEmpty());
        if (r.getId().equals(o.rider())) return;
        LocalDateTime time = now(); // 必须在所有锁等待结束之后另起语句
        require("OPEN".equals(o.state()), "无法抢单，当前状态 " + o.state());
        require(time.isBefore(o.deadline()), "已超过抢单截止时间");
        require(location.isEligible(r, time), "请更新位置或检查在途单量");
        require(
                location.distanceKm(o.lng(), o.lat(), r.getLongitude(), r.getLatitude())
                        <= o.radius(),
                "已超出抢单范围");
        require(
                riders.tryClaimForOrder(
                                r.getId(),
                                1,
                                RiderCapacity.MAX_CONCURRENT_ORDERS,
                                location.ttlSeconds())
                        == 1,
                "骑手不可接单");
        require(
                db.update(
                                """
                                UPDATE grab_order SET rider_id=?,state='ASSIGNED',next_at=NULL
                                WHERE id=? AND state='OPEN' AND rider_id IS NULL AND deadline>UTC_TIMESTAMP(6)
                                """,
                                r.getId(),
                                id)
                        == 1,
                "订单已失效");
        index.evictDetailCache(r.getId());
        index.synchronizeDispatchIndexAfterCommit(r.getId());
        emit(o, r.getId(), "ASSIGNED");
    }

    static void access(boolean ok) {
        if (!ok) throw new AccessDeniedException("无权操作此订单");
    }

    static void require(boolean ok, String msg) {
        if (!ok) throw new ConflictException(msg);
    }

    void cancel(Order o, String reason) {
        db.update(
                """
                UPDATE grab_order SET state='CANCELLED',reason=?,next_at=NULL,
                payment=IF(payment='PAID','REFUNDED',payment) WHERE id=?
                """,
                reason,
                o.id());
        emit(o, o.rider(), "CANCELLED");
    }

    private void release(Order o) {
        require(riders.releaseOrderSlot(o.rider()) == 1, "骑手在途计数异常");
        index.evictDetailCache(o.rider());
        index.synchronizeDispatchIndexAfterCommit(o.rider());
    }

    public void change(AccountPrincipal user, long id, String action) {
        long actor = user.accountId();
        // 释放名额的操作与抢单使用相同锁序。绑定后不允许更换骑手。
        Long locked = null;
        if ("approve".equals(action) || "complete".equals(action)) {
            var list =
                    db.queryForList(
                            "SELECT rider_id FROM grab_order WHERE id=? AND rider_id IS NOT NULL",
                            Long.class,
                            id);
            if (!list.isEmpty()) locked = riders.selectByIdForUpdate(list.getFirst()).getId();
        }
        Order o = lock(id);
        String s = o.state();
        switch (user.role()) {
            case "CUSTOMER" -> {
                access(actor == o.customer());
                switch (action) {
                    case "pay" -> {
                        if (!s.equals("UNPAID")) {
                            require(!s.equals("CANCELLED"), "订单已取消");
                            return;
                        }
                        db.update(
                                "UPDATE grab_order SET state='PAID',payment='PAID' WHERE id=?", id);
                    }
                    case "cancel" -> {
                        if (s.equals("CANCELLED")) return;
                        require(Set.of("UNPAID", "PAID", "OPEN").contains(s), "骑手已接单，请申请取消");
                        cancel(o, "用户取消");
                        return;
                    }
                    case "request" -> {
                        require(Set.of("ASSIGNED", "READY", "DELIVERING").contains(s), "不能申请取消");
                        if (db.update("INSERT IGNORE INTO grab_review(order_id) VALUES(?)", id)
                                == 0) return;
                    }
                    default -> throw invalid();
                }
            }
            case "MERCHANT" -> {
                access(
                        !db.queryForList(
                                        "SELECT id FROM merchant WHERE id=? AND account_id=? AND"
                                                + " enabled=1",
                                        o.merchant(),
                                        actor)
                                .isEmpty());
                switch (action) {
                    case "confirm" -> {
                        if (o.deadline() != null) return;
                        require(s.equals("PAID"), "仅已支付订单可确认");
                        db.update(
                                """
                                UPDATE grab_order SET state='OPEN',opened_at=UTC_TIMESTAMP(6),
                                deadline=UTC_TIMESTAMP(6)+INTERVAL 120 SECOND,next_at=UTC_TIMESTAMP(6) WHERE id=?
                                """,
                                id);
                        scheduleWakeup(id, true);
                    }
                    case "reject" -> {
                        require(s.equals("PAID"), "当前不能拒单");
                        cancel(o, "商家拒单");
                        return;
                    }
                    case "ready" -> {
                        if (s.equals("READY")) return;
                        require(s.equals("ASSIGNED"), "骑手接单后才能备货");
                        db.update("UPDATE grab_order SET state='READY' WHERE id=?", id);
                    }
                    default -> throw invalid();
                }
            }
            case "RIDER" -> {
                access(rider(actor).getId().equals(o.rider()));
                switch (action) {
                    case "pickup" -> {
                        if (s.equals("DELIVERING")) return;
                        require(s.equals("READY"), "尚未备好");
                        db.update("UPDATE grab_order SET state='DELIVERING' WHERE id=?", id);
                    }
                    case "complete" -> {
                        if (s.equals("DONE")) return;
                        require(s.equals("DELIVERING") && o.rider().equals(locked), "仅配送中可完成");
                        release(o);
                        db.update("UPDATE grab_order SET state='DONE' WHERE id=?", id);
                        db.update(
                                "UPDATE grab_review SET"
                                        + " decision='CLOSED',reviewed_at=UTC_TIMESTAMP(6) WHERE"
                                        + " order_id=? AND decision='PENDING'",
                                id);
                    }
                    default -> throw invalid();
                }
            }
            case "ADMIN" -> {
                boolean approve = "approve".equals(action);
                if (!approve && !"deny".equals(action)) throw invalid();
                require(Set.of("ASSIGNED", "READY", "DELIVERING").contains(s), "订单已结束");
                require(
                        db.update(
                                        """
                                        UPDATE grab_review SET decision=?,reviewer=?,reviewed_at=UTC_TIMESTAMP(6)
                                        WHERE order_id=? AND decision='PENDING'
                                        """,
                                        approve ? "APPROVED" : "DENIED",
                                        actor,
                                        id)
                                == 1,
                        "没有待审核申请");
                if (approve) {
                    require(o.rider().equals(locked), "请刷新后重试");
                    release(o);
                    cancel(o, "平台审核通过");
                    return;
                }
            }
            default -> throw new AccessDeniedException("仅可查询");
        }
        emit(o, o.rider(), action);
    }

    private IllegalArgumentException invalid() {
        return new IllegalArgumentException("不支持此操作");
    }
}
