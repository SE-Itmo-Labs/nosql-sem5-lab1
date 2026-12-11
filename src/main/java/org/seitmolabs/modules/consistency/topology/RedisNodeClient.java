package org.seitmolabs.modules.consistency.topology;

import java.util.Properties;

import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

public record RedisNodeClient(
        RedisNodeId id,
        RedisNodeRole role,
        String host,
        int port,
        RedissonClient client,
        StringRedisTemplate template
) implements AutoCloseable {

    public static RedisNodeClient of(RedisTopologyProperties.Node node,
            RedissonClient client, StringRedisTemplate template) {
        return new RedisNodeClient(new RedisNodeId(node.getId()), node.getRole(), node.getHost(), node.getPort(),
                client, template);
    }

    public <T> T execute(RedisCallback<T> command) {
        return template.execute(command);
    }

    public Properties replicationInfo() {
        return execute((RedisConnection connection) -> connection.serverCommands().info("replication"));
    }

    @Override
    public void close() {
        client.shutdown();
    }
}
