package com.kll.deliverydispatch.grab;

import com.kll.deliverydispatch.merchant.service.ShopDirectory;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/** Only account targets cross processes. No order details or business actions. */
@Configuration(proxyBeanMethods = false)
@Profile("grab-cluster")
public class GrabBroadcast {
    private final String origin = UUID.randomUUID().toString();
    private final String channel;
    private final String shops;
    private final StringRedisTemplate redis;

    public GrabBroadcast(StringRedisTemplate redis, @Value("${GRAB_NAMESPACE:delivery-v2}") String namespace) {
        this.redis = redis;
        this.shops = namespace + ":shops:invalidate";
        this.channel = namespace + ":refresh";
    }

    void publish(Set<Long> accounts) {
        String ids = accounts.stream().map(String::valueOf).collect(Collectors.joining(","));
        redis.convertAndSend(channel, origin + " " + ids);
    }

    @Bean
    RedisMessageListenerContainer grabListener(RedisConnectionFactory factory, GrabEvents events, ShopDirectory directory) {
        var listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(factory);
        listener.addMessageListener((message, pattern) -> {
            var parts = new String(message.getBody(), StandardCharsets.UTF_8).split(" ", 2);
            if (parts.length != 2 || origin.equals(parts[0])) return;
            var ids = Arrays.stream(parts[1].split(",")).map(Long::valueOf).collect(Collectors.toSet());
            events.received(ids);
        }, new ChannelTopic(channel));
        listener.addMessageListener((message, pattern) -> directory.invalidateLocal(),
                new ChannelTopic(shops));
        return listener;
    }
}
