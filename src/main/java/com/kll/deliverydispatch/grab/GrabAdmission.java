package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.common.exception.ConflictException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Advisory admission for competing riders. Only GrabService may assign an order. */
@Service
@RequiredArgsConstructor
public class GrabAdmission {
  private static final DefaultRedisScript<Long> ENTER = script("grab_enter");
  private static final DefaultRedisScript<Long> FINISH = script("grab_finish");
  private final StringRedisTemplate redis;
  private final GrabService orders;
  private final MeterRegistry metrics;

  @Value("${dispatch.grab.admission:false}")
  private boolean enabled;

  @Value("${GRAB_NAMESPACE:delivery-v2}")
  private String namespace;

  private static DefaultRedisScript<Long> script(String name) {
    var lua = new DefaultRedisScript<Long>();
    lua.setLocation(new ClassPathResource("lua/" + name + ".lua"));
    lua.setResultType(Long.class);
    return lua;
  }

  private void count(String path) {
    metrics.counter("dispatch.grab.admission", "path", path).increment();
  }

  @Transactional(propagation = Propagation.NEVER)
  public void accept(long account, long id) {
    if (!enabled) {
      count("direct");
      orders.accept(account, id);
      return;
    }
    var key = List.of(namespace + ":admission:" + id);
    String token = UUID.randomUUID().toString();
    String winner = "done:" + account;
    long result = enter(key, token, winner);
    if (result == -1) {
      count("filtered");
      throw new ConflictException("订单已被其他骑手接走");
    }
    if (result != 1) {
      count(result == 2 ? "replay" : result == 0 ? "busy" : "degraded");
      orders.accept(account, id);
      return;
    }
    count("claimed");
    boolean committed = false;
    try {
      orders.accept(account, id);
      committed = true;
    } finally {
      try {
        redis.execute(FINISH, key, token, committed ? winner : "");
      } catch (DataAccessException e) {
        // The key expires by itself. A cleanup error must not change the business result.
        count("cleanup_error");
      }
    }
  }

  private long enter(List<String> key, String token, String winner) {
    try {
      for (int attempt = 0; ; attempt++) {
        Long result = redis.execute(ENTER, key, token, winner);
        if (result == null) return 3;
        if (result != 0 || attempt == 3 || Thread.currentThread().isInterrupted()) return result;
        // A busy key alone cannot prove that the first rider was eligible.
        int delay = 5 << attempt;
        LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(delay, 2L * delay) * 1_000_000L);
      }
    } catch (DataAccessException e) {
      return 3;
    }
  }
}
