package com.kll.deliverydispatch.order.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kll.deliverydispatch.order.entity.DispatchOutboxMessage;
import com.kll.deliverydispatch.order.event.DispatchEventTypes;
import com.kll.deliverydispatch.order.mapper.DispatchOutboxMapper;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DispatchOutboxPublisherTest {

    @Mock
    private DispatchOutboxMapper dispatchOutboxMapper;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    private DispatchOutboxPublisher dispatchOutboxPublisher;

    @BeforeEach
    void setUp() {
        dispatchOutboxPublisher = new DispatchOutboxPublisher(
                dispatchOutboxMapper, rocketMQTemplate, new ObjectMapper().findAndRegisterModules());
    }

    @Test
    void shouldMarkOutboxPublishedAfterRocketMqAcceptsEvent() {
        DispatchOutboxMessage message = pendingMessage();
        SendResult sendResult = new SendResult();
        sendResult.setSendStatus(SendStatus.SEND_OK);
        sendResult.setMsgId("MSG-1");
        when(dispatchOutboxMapper.candidates(20)).thenReturn(List.of(message));
        when(rocketMQTemplate.syncSend(eq(DispatchRocketMqConstants.DESTINATION), startsWith("{")))
                .thenReturn(sendResult);
        when(dispatchOutboxMapper.published(eq(7L), anyString())).thenReturn(1);

        dispatchOutboxPublisher.publishPendingMessages();

        verify(dispatchOutboxMapper).published(eq(7L), anyString());
    }

    @Test
    void shouldKeepOutboxPendingWhenRocketMqWriteFails() {
        DispatchOutboxMessage message = pendingMessage();
        when(dispatchOutboxMapper.candidates(20)).thenReturn(List.of(message));
        when(rocketMQTemplate.syncSend(eq(DispatchRocketMqConstants.DESTINATION), startsWith("{")))
                .thenThrow(new IllegalStateException("RocketMQ unavailable"));

        dispatchOutboxPublisher.publishPendingMessages();

        verify(dispatchOutboxMapper, never()).published(eq(7L), anyString());
    }

    @Test
    void expiredTimerUsesNormalDeliverySoTheConsumerRechecksTheDatabase() {
        var message = pendingMessage();
        message.setDeliverAt(java.time.LocalDateTime.of(2000, 1, 1, 0, 0));
        when(dispatchOutboxMapper.candidates(20)).thenReturn(List.of(message));
        dispatchOutboxPublisher.publishPendingMessages();
        verify(rocketMQTemplate).syncSend(eq(DispatchRocketMqConstants.DESTINATION), startsWith("{"));
        verify(dispatchOutboxMapper).failed(eq(7L), anyString(), eq(5), eq("NO_RESULT"));
    }

    @Test
    void retriesKeepTheOriginalUtcDeadlineAndCapBackoff() {
        var message = pendingMessage();
        message.setFailures(7);
        message.setDeliverAt(java.time.LocalDateTime.of(2099, 1, 1, 0, 0));
        when(dispatchOutboxMapper.claim(eq(7L), anyString(), eq(7))).thenReturn(1);
        when(dispatchOutboxMapper.candidates(20)).thenReturn(List.of(message));
        dispatchOutboxPublisher.publishPendingMessages();
        verify(rocketMQTemplate).syncSendDeliverTimeMills(eq(DispatchRocketMqConstants.DESTINATION),
                startsWith("{"), eq(java.time.Instant.parse("2099-01-01T00:00:00Z").toEpochMilli()));
        verify(dispatchOutboxMapper).failed(eq(7L), anyString(), eq(300), eq("NO_RESULT"));
    }

    private DispatchOutboxMessage pendingMessage() {
        DispatchOutboxMessage message = new DispatchOutboxMessage();
        message.setId(7L);
        message.setFailures(0);
        message.setCreatedAt(java.time.LocalDateTime.now());
        org.mockito.Mockito.lenient().when(dispatchOutboxMapper.claim(eq(7L), anyString(), eq(0))).thenReturn(1);
        message.setOrderId(42L);
        message.setEventType(DispatchEventTypes.DISPATCH_REQUEST);
        message.setStatus(DispatchOutboxMessage.PENDING);
        return message;
    }
}
