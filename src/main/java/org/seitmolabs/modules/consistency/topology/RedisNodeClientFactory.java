package org.seitmolabs.modules.consistency.topology;

import java.time.Duration;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.seitmolabs.modules.consistency.topology.builders.RedisNodeAddressBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class RedisNodeClientFactory {

    private final int connectTimeoutMs;
    private final int commandTimeoutMs;

    public RedisNodeClientFactory(
            @Value("${spring.data.redis.connect-timeout}") Duration connectTimeout,
            @Value("${spring.data.redis.timeout}") Duration commandTimeout
    ) {
        connectTimeoutMs = Math.toIntExact(connectTimeout.toMillis());
        commandTimeoutMs = Math.toIntExact(commandTimeout.toMillis());
    }

    public RedissonClient createClient(RedisTopologyProperties.Node node) {
        Config config = new Config();
        config.setCodec(StringCodec.INSTANCE);
        config.setLazyInitialization(true);
        config.useSingleServer()
                .setAddress(RedisNodeAddressBuilder.build(node))
                .setConnectTimeout(connectTimeoutMs)
                .setTimeout(commandTimeoutMs)
                .setRetryAttempts(0)
                .setConnectionMinimumIdleSize(1);
        return Redisson.create(config);
    }

    public RedisNodeClient createReplica(RedisTopologyProperties.Node node) {
        RedissonClient client = createClient(node);
        return RedisNodeClient.of(node, client, new StringRedisTemplate(new RedissonConnectionFactory(client)));
    }
}
