package com.kll.deliverydispatch.order.mq;

import com.kll.deliverydispatch.common.audit.OperationLogService;
import com.kll.deliverydispatch.common.exception.ConflictException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Only V2 events parked by the publisher may be replayed through this route. */
@RestController
@RequestMapping("/api/v2/admin/outbox")
@RequiredArgsConstructor
public class OutboxAdminController {
    private final JdbcTemplate db;
    private final OperationLogService audit;

    public record Replay(@NotBlank @Size(max = 255) String reason) {}

    @GetMapping("/failed")
    public List<Map<String, Object>> failed(@RequestParam(defaultValue = "0") long after) {
        return db.queryForList("""
                SELECT id,order_id,event_type,failures,last_error,deliver_at,created_at
                FROM dispatch_outbox WHERE status=2 AND event_type LIKE 'V2:%' AND id>?
                ORDER BY id LIMIT 50
                """, after);
    }

    @PostMapping("/{id}/replay")
    @Transactional
    public void replay(@PathVariable long id, @Valid @RequestBody Replay replay) {
        var rows = db.queryForList("""
                SELECT failures,last_error,event_type FROM dispatch_outbox
                WHERE id=? AND status=2 AND event_type LIKE 'V2:%' FOR UPDATE
                """, id);
        if (rows.isEmpty()) throw new ConflictException("只允许重放已暂停的 V2 事件");
        db.update("""
                UPDATE dispatch_outbox SET status=0,failures=0,last_error=NULL,
                    available_at=UTC_TIMESTAMP(6),claim_token=NULL WHERE id=?
                """, id);
        audit.record("OUTBOX_REPLAY", "OUTBOX", id, rows.getFirst(), Map.of("status", 0), replay.reason());
    }
}
