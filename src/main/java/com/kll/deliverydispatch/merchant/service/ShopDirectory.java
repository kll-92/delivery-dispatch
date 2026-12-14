package com.kll.deliverydispatch.merchant.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

/** Display data only. Order creation checks merchant and account status in MySQL. */
@Service
public class ShopDirectory {
  public record Changed() {}

  public record Shop(long id, String name, String address) {}

  private final JdbcTemplate db;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final MeterRegistry metrics;
  private final String key;
  private final Cache<String, List<Shop>> local =
      Caffeine.newBuilder().maximumSize(1).expireAfterWrite(Duration.ofSeconds(2)).build();

  public ShopDirectory(
      JdbcTemplate db,
      StringRedisTemplate redis,
      ObjectMapper json,
      MeterRegistry metrics,
      @Value("${GRAB_NAMESPACE:delivery-v2}") String namespace) {
    this.db = db;
    this.redis = redis;
    this.json = json;
    this.metrics = metrics;
    this.key = namespace + ":shops";
  }

  private void count(String path) {
    metrics.counter("dispatch.grab.shops", "path", path).increment();
  }

  public List<Shop> shops() {
    count("requests");
    return local.get(key, ignored -> load());
  }

  private List<Shop> load() {
    String version;
    try {
      version = redis.opsForValue().get(key + ":version");
      String raw = redis.opsForValue().get(key + ":" + (version == null ? "initial" : version));
      if (raw != null) {
        try {
          List<Shop> shops = List.of(json.readValue(raw, Shop[].class));
          count("redis");
          return shops;
        } catch (JsonProcessingException | NullPointerException ex) {
          count("invalid");
        }
      }
    } catch (DataAccessException ex) {
      count("degraded");
      return fromDatabase();
    }
    var shops = fromDatabase();
    try {
      // A concurrent update rotates the version, so an old read cannot repopulate the new key.
      redis
          .opsForValue()
          .set(
              key + ":" + (version == null ? "initial" : version),
              json.writeValueAsString(shops),
              Duration.ofSeconds(ThreadLocalRandom.current().nextInt(25, 36)));
    } catch (DataAccessException | JsonProcessingException ex) {
      count("write_error");
    }
    return shops;
  }

  private List<Shop> fromDatabase() {
    count("mysql");
    return List.copyOf(
        db.query(
            """
            SELECT m.id,m.name,m.address FROM merchant m JOIN app_account a ON m.account_id=a.id
            WHERE m.enabled=1 AND a.enabled=1 ORDER BY m.id
            """,
            (rs, n) -> new Shop(rs.getLong(1), rs.getString(2), rs.getString(3))));
  }

  @TransactionalEventListener
  public void changed(Changed event) {
    try {
      redis.opsForValue().set(key + ":version", UUID.randomUUID().toString());
      redis.convertAndSend(key + ":invalidate", "changed");
    } catch (DataAccessException ex) {
      count("invalidation_error");
    } finally {
      invalidateLocal();
    }
  }

  public void invalidateLocal() {
    local.invalidate(key);
  }
}
