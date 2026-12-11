package org.seitmolabs.modules.consistency.topology;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.seitmolabs.common.exceptions.BadRequestException;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;

/**
 * Хранение подключения к узлам
 * */
@Component
@RequiredArgsConstructor
public class RedisNodeRegistry {

    private final RedisTopologyProperties properties;
    private final RedisNodeClientFactory clientFactory;
    private final RedissonClient primaryClient;
    private final StringRedisTemplate primaryTemplate;

    private Map<RedisNodeId, RedisNodeClient> clients = Map.of();

    private RedisNodeClient primary;


    @PostConstruct
    void connect() {
        Map<RedisNodeId, RedisNodeClient> created = new LinkedHashMap<>();
        List<RedisNodeClient> createdReplicas = new ArrayList<>();
        primary = RedisNodeClient.of(properties.primary(), primaryClient, primaryTemplate);

        try {
            for (RedisTopologyProperties.Node definition : properties.getNodes()) {
                validateDefinition(definition);
                if (created.containsKey(new RedisNodeId(definition.getId()))) {
                    throw new IllegalStateException("Повторяется Redis nodeId: " + definition.getId());
                }
                RedisNodeClient node = primary;
                if (definition.getRole() == RedisNodeRole.REPLICA) {
                    node = clientFactory.createReplica(definition);
                    createdReplicas.add(node);
                }
                created.put(node.id(), node);
            }
            clients = Collections.unmodifiableMap(created);
        } catch (RuntimeException exception) {
            createdReplicas.forEach(RedisNodeClient::close);
            throw exception;
        }
    }

    @PreDestroy
    void disconnect() {
        // Spring owns the shared primary client; the registry owns only replica clients.
        replicas().forEach(RedisNodeClient::close);
    }

    public RedisNodeClient primary() {
        return primary;
    }

    public List<RedisNodeClient> replicas() {

        return clients.values().stream()
                .filter(client -> client.role() == RedisNodeRole.REPLICA)
                .toList();

    }

    public List<RedisNodeClient> all() {

        return List.copyOf(clients.values());
    }

    public RedisNodeClient get(String nodeId) {

        RedisNodeClient client = clients.get(new RedisNodeId(nodeId));

        if (client == null) {
            throw new BadRequestException("Неизвестный Redis-узел: " + nodeId);
        }
        return client;
    }

    public RedisNodeClient requireReplica(String nodeId) {

        RedisNodeClient client = get(nodeId);

        if (client.role() != RedisNodeRole.REPLICA) {

            throw new BadRequestException("Операция доступна только для реплики: " + nodeId);
        }
        return client;
    }

    private void validateDefinition(RedisTopologyProperties.Node definition) {

        if (definition.getRole() == null
                || definition.getHost() == null
                || definition.getHost().isBlank()
                || definition.getPort() <= 0) {
            throw new IllegalStateException("Redis-узел настроен не полностью: " + definition.getId());
        }
    }
}
