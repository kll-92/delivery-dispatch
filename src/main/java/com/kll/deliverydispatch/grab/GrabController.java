package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.rider.location.RiderLocationPolicy;
import com.kll.deliverydispatch.merchant.service.ShopDirectory;
import com.kll.deliverydispatch.security.AccountPrincipal;

import jakarta.validation.Valid;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/v2")
@RequiredArgsConstructor
public class GrabController {
    private final GrabService service;
    private final GrabAdmission admission;
    private final JdbcTemplate db;
    private final RiderLocationPolicy location;

    private final ShopDirectory directory;

    // Keep the cursor scan local to the hall. Older schemas can ignore the hint.
    @Value("${dispatch.grab.hall-index-hint:true}")
    private boolean hallIndexHint;

    @GetMapping("/customer/shops")
    public List<ShopDirectory.Shop> shops() {
        return directory.shops();
    }

    @PostMapping("/customer/orders")
    public Map<String, Long> create(
            @AuthenticationPrincipal AccountPrincipal p,
            @Valid @RequestBody GrabService.Form form) {
        return Map.of("id", service.create(p.accountId(), form));
    }

    @PatchMapping("/rider/orders/{id}/accept")
    public void accept(@AuthenticationPrincipal AccountPrincipal p, @PathVariable long id) {
        admission.accept(p.accountId(), id);
    }

    @PatchMapping({
        "/customer/orders/{id}/{action}", "/merchant/orders/{id}/{action}",
        "/rider/orders/{id}/{action}", "/admin/orders/{id}/{action}"
    })
    public void change(
            @AuthenticationPrincipal AccountPrincipal p,
            @PathVariable long id,
            @PathVariable String action) {
        service.change(p, id, action);
    }

    @GetMapping("/orders")
    public List<Map<String, Object>> orders(
            @AuthenticationPrincipal AccountPrincipal p,
            @RequestParam(defaultValue = "9223372036854775807") long before) {
        String where =
                switch (p.role()) {
                    case "CUSTOMER" -> "o.customer_id=?";
                    case "MERCHANT" -> "m.account_id=?";
                    case "RIDER" -> "r.account_id=?";
                    case "ADMIN", "DISPATCHER" -> "? IS NOT NULL";
                    default ->
                            throw new org.springframework.security.access.AccessDeniedException(
                                    "无权查看");
                };
        return db.queryForList(
                """
                SELECT o.id,o.shop,o.pickup,o.recipient,o.phone,o.address,o.fee,o.state,o.payment,o.reason,
                       o.rider_id,o.turn,o.radius_km,v.decision,
                       GREATEST(0,CEIL(TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(6),deadline)/1000000)) remaining
                FROM grab_order o JOIN merchant m ON m.id=o.merchant_id
                LEFT JOIN rider r ON r.id=o.rider_id LEFT JOIN grab_review v ON v.order_id=o.id
                WHERE
                """
                        + where
                        + " AND o.id<? ORDER BY o.id DESC LIMIT 50",
                p.accountId(),
                before);
    }

    @GetMapping("/ops/rounds/{id}")
    public List<Map<String, Object>> rounds(@PathVariable long id) {
        return db.queryForList("SELECT * FROM grab_round WHERE order_id=? ORDER BY turn", id);
    }

    @GetMapping("/ops/summary")
    public List<Map<String, Object>> summary() {
        return db.queryForList("SELECT state,COUNT(*) total FROM grab_order GROUP BY state");
    }

    @GetMapping("/rider/status")
    public Map<String, Object> status(@AuthenticationPrincipal AccountPrincipal p) {
        var r = service.rider(p.accountId());
        return Map.of(
                "count",
                r.getCurrentOrderCount(),
                "enabled",
                r.getStatus() == 1,
                "fresh",
                location.isFresh(r, service.now()) && location.hasValidCoordinates(r));
    }

    @GetMapping("/rider/hall")
    public List<Map<String, Object>> hall(
            @AuthenticationPrincipal AccountPrincipal p,
            @RequestParam(defaultValue = "0") long after) {
        var r = service.rider(p.accountId());
        if (!location.isEligible(r, service.now())) return List.of();
        return db.queryForList(
                """
                SELECT %s id,shop,fee,radius_km,CEIL(TIMESTAMPDIFF(MICROSECOND,UTC_TIMESTAMP(6),deadline)/1000000) remaining,
                ST_Distance_Sphere(POINT(lng,lat),POINT(?,?),6371008.8) meters
                FROM grab_order WHERE state='OPEN' AND deadline>UTC_TIMESTAMP(6) AND id>?
                  AND lat BETWEEN ?-0.046 AND ?+0.046
                HAVING meters<=radius_km*1000 ORDER BY id LIMIT 50
                """.formatted(hallIndexHint ? "/*+ INDEX(grab_order idx_grab_state_id) */" : ""),
                r.getLongitude(),
                r.getLatitude(),
                after,
                r.getLatitude(),
                r.getLatitude());
    }
}
