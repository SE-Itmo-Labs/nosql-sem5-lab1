package org.seitmolabs;

import java.time.Duration;

import org.redisson.api.RedissonClient;
import org.seitmolabs.modules.consistency.topology.RedisNodeClientFactory;
import org.seitmolabs.modules.consistency.topology.RedisTopologyProperties;

public final class RedisTestSupport {

    private RedisTestSupport() {
    }

    public static RedissonClient client(String host, int port) {
        var node = new RedisTopologyProperties.Node();
        node.setHost(host);
        node.setPort(port);
        return new RedisNodeClientFactory(Duration.ofSeconds(3), Duration.ofSeconds(3)).createClient(node);
    }
}
