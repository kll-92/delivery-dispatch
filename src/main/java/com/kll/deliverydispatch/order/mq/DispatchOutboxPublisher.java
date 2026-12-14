package com.kll.deliverydispatch.order.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kll.deliverydispatch.order.entity.DispatchOutboxMessage;
import com.kll.deliverydispatch.order.mapper.DispatchOutboxMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

@Component
@ConditionalOnProperty(prefix = "dispatch.messaging", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class DispatchOutboxPublisher {
    private final DispatchOutboxMapper mapper;
    private final RocketMQTemplate mq;
    private final ObjectMapper json;

    @Scheduled(fixedDelayString = "${dispatch.outbox.publish-delay-ms:5000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void publishPendingMessages() {
        for (var event : mapper.candidates(20)) {
            try {
                publish(event);
            } catch (RuntimeException ex) {
                // A failed receipt update leaves a recoverable lease. Never overwrite a newer owner.
                log.error("Outbox 领取或回写异常，outboxId={}", event.getId(), ex);
            }
        }
    }

    private void publish(DispatchOutboxMessage event) {
        long id = event.getId();
        String token = UUID.randomUUID().toString();
        int failures = event.getFailures();
        if (mapper.claim(id, token, failures) != 1) return;
        SendResult result;
        try {
            String payload = json.writeValueAsString(new DispatchMessage(id, event.getOrderId(),
                    event.getEventType(), event.getTraceId(), event.getCreatedAt().toInstant(ZoneOffset.UTC)));
            var at = event.getDeliverAt();
            long target = at == null ? 0 : at.toInstant(ZoneOffset.UTC).toEpochMilli();
            result = target > System.currentTimeMillis()
                    ? mq.syncSendDeliverTimeMills(DispatchRocketMqConstants.DESTINATION, payload, target)
                    : mq.syncSend(DispatchRocketMqConstants.DESTINATION, payload);
        } catch (JsonProcessingException | RuntimeException ex) {
            retry(id, token, failures, ex.getClass().getSimpleName());
            return;
        }
        if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
            retry(id, token, failures, result == null ? "NO_RESULT" : String.valueOf(result.getSendStatus()));
            return;
        }
        if (mapper.published(id, token) == 1) {
            log.info("派单 Outbox 已发布到 RocketMQ，outboxId={}, messageId={}", id, result.getMsgId());
        } else {
            log.warn("忽略过期发送回执，outboxId={}", id);
        }
    }

    private void retry(long id, String token, int failures, String error) {
        int seconds = Math.min(300, 5 << Math.min(6, failures));
        if (mapper.failed(id, token, seconds, error.substring(0, Math.min(96, error.length()))) != 1) {
            log.warn("忽略过期失败回执，outboxId={}", id);
        } else if (failures >= 7) {
            log.error("Outbox 已暂停，请核查重放，outboxId={}, reason={}", id, error);
        } else {
            log.warn("Outbox 将重试，outboxId={}, delay={}s, reason={}", id, seconds, error);
        }
    }
}
