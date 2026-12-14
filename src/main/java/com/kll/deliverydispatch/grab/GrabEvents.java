package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.security.AccountPrincipal;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.session.SessionRepository;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.concurrent.*;

@RestController
@RequiredArgsConstructor
@Slf4j
public class GrabEvents {
    private final JdbcTemplate db;
    private final GrabMatcher matcher;
    private final ObjectProvider<GrabBroadcast> broadcasts;
    private final ObjectProvider<SessionRepository<?>> sessions;
    private record Client(long account, String session) {}
    private final Map<SseEmitter, Client> clients = new ConcurrentHashMap<>();
    private final Queue<Runnable> pending = new ArrayBlockingQueue<>(4096);

    @ExceptionHandler(
            org.springframework.web.context.request.async.AsyncRequestNotUsableException.class)
    public void disconnected() {
        // 对端已经断开，不能再向 event-stream 写 JSON 错误。
    }

    @GetMapping("/api/v2/events")
    public SseEmitter connect(@AuthenticationPrincipal AccountPrincipal p, HttpSession session) {
        var stream = new SseEmitter(300000L);
        Runnable close = () -> clients.remove(stream);
        stream.onTimeout(close);
        stream.onCompletion(close);
        stream.onError(e -> close.run());
        clients.put(stream, new Client(p.accountId(), session.getId()));
        send(stream, "connected");
        return stream;
    }

    private void send(SseEmitter stream, String hint) {
        try {
            stream.send(SseEmitter.event().data(hint));
        } catch (Exception ex) {
            clients.remove(stream);
            stream.complete();
        }
    }

    void received(Set<Long> accounts) {
        if (!clients.isEmpty()) enqueue(() -> local(accounts));
    }

    private void local(Set<Long> accounts) {
        clients.forEach((stream, client) -> {
            if (accounts.contains(client.account())) send(stream, "refresh");
        });
    }

    private void refresh(Set<Long> accounts) {
        if (accounts.isEmpty()) return;
        local(accounts);
        broadcasts.ifAvailable(bus -> {
            try {
                bus.publish(accounts);
            } catch (RuntimeException e) {
                log.warn("跨节点提示失败，客户端重查大厅恢复", e);
            }
        });
    }

    private boolean noAudience() {
        return clients.isEmpty() && broadcasts.getIfAvailable() == null;
    }

    @TransactionalEventListener
    public void notifyRiders(GrabRoundWriter.Alerts alerts) {
        if (noAudience()) return;
        // 一轮仅查一次订单，SSE 始终在事务提交之后执行。
        enqueue(
                () -> {
                    if (noAudience()
                            || db.queryForList(
                                            "SELECT id FROM grab_order WHERE id=? AND state='OPEN'"
                                                + " AND deadline>UTC_TIMESTAMP(6)",
                                            alerts.order())
                                    .isEmpty()) return;
                    refresh(alerts.accounts());
                });
    }

    private void enqueue(Runnable task) {
        if (!pending.offer(task)) log.warn("提示队列已满，依赖大厅刷新与到期扫描恢复");
    }

    @TransactionalEventListener
    public void changed(GrabService.Changed e) {
        enqueue(() -> handle(e.order(), e.type()));
    }

    // 本地提交与 MQ 均可唤醒。只广播刷新提示，不在消费回调中重复备货、扣款或释放容量。
    public void handle(long id, String type) {
        if ("V2:expire:0".equals(type)) {
            matcher.expireDue(id);
            return;
        }
        if (type.startsWith("V2:expand:")) {
            matcher.advance(id, Integer.parseInt(type.substring("V2:expand:".length())));
            return;
        }
        if ("V2:confirm:0".equals(type)) matcher.advance(id, 0);
        if (noAudience()) return;
        var targets = new HashSet<Long>();
        if (type.startsWith("V2:ASSIGNED:") || type.startsWith("V2:CANCELLED:")) {
            db.queryForList(
                            """
                            SELECT r.account_id FROM grab_notice n JOIN rider r ON r.id=n.rider_id
                            WHERE n.order_id=? AND r.account_id IS NOT NULL
                            """,
                            Long.class,
                            id)
                    .forEach(targets::add);
        }
        var accounts =
                db.queryForList(
                        """
                        SELECT o.customer_id,m.account_id,r.account_id AS rider FROM grab_order o
                        JOIN merchant m ON m.id=o.merchant_id LEFT JOIN rider r ON r.id=o.rider_id WHERE o.id=?
                        """,
                        id);
        for (var row : accounts) for (Object a : row.values()) if (a != null) targets.add((Long) a);
        refresh(targets);
    }

    @Scheduled(fixedDelay = 200)
    public void drain() {
        for (int i = 0; i < 100; i++) {
            Runnable task = pending.poll();
            if (task == null) break;
            try {
                task.run();
            } catch (RuntimeException e) {
                log.warn("实时提示失败，客户端将重新查询", e);
            }
        }
    }

    @Scheduled(fixedDelayString = "${dispatch.grab.heartbeat-ms:20000}")
    public void heartbeat() {
        if (clients.isEmpty()) return;
        var repository = sessions.getIfAvailable();
        var enabled = new HashMap<Long, Boolean>();
        clients.forEach((stream, client) -> {
            try {
                if ((repository == null || repository.findById(client.session()) != null)
                        && enabled.computeIfAbsent(client.account(), id ->
                                !db.queryForList("SELECT id FROM app_account WHERE id=? AND enabled=1",
                                        Long.class, id).isEmpty())) {
                    send(stream, "ping");
                    return;
                }
            } catch (RuntimeException e) {
                log.warn("会话复核失败，关闭推送连接", e);
            }
            clients.remove(stream);
            stream.complete();
        });
    }
}
