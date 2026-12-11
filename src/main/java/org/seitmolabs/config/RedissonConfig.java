package org.seitmolabs.config;

import org.redisson.api.RedissonClient;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.seitmolabs.modules.consistency.topology.RedisNodeClientFactory;
import org.seitmolabs.modules.consistency.topology.RedisTopologyProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RedissonConfig {

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisTopologyProperties topology, RedisNodeClientFactory clients) {
        return clients.createClient(topology.primary());
    }

    @Bean
    public RedissonConnectionFactory redisConnectionFactory(RedissonClient redissonClient) {
        return new RedissonConnectionFactory(redissonClient);
    }
}
