package io.github.kiravideo.infra.redis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.session.data.redis.config.annotation.SpringSessionRedisConnectionFactory;

import java.time.Duration;

/** HA deployments physically separate disposable caches from authenticated sessions. */
@Configuration(proxyBeanMethods = false)
@Profile(RedisHaConnections.CACHE_PROFILE)
public class RedisHaConnections {
    public static final String CACHE_PROFILE = "redis-ha & !worker";
    public static final String CACHE_MASTER = "kiravideo-cache";

    @Bean
    @Primary
    LettuceConnectionFactory redisConnectionFactory(
            @Value("${kiravideo.redis-ha.cache-nodes}") String nodes,
            @Value("${kiravideo.redis-ha.cache-password}") String password) {
        return factory(CACHE_MASTER, nodes, password);
    }

    @Bean
    @ConditionalOnProperty(
            prefix = "kiravideo.features",
            name = "redis-session",
            havingValue = "true")
    @SpringSessionRedisConnectionFactory
    LettuceConnectionFactory sessionRedisConnectionFactory(
            @Value("${kiravideo.redis-ha.session-nodes}") String nodes,
            @Value("${kiravideo.redis-ha.session-password}") String password) {
        return factory("kiravideo-session", nodes, password);
    }

    private static LettuceConnectionFactory factory(String master, String nodes, String password) {
        var sentinel = new RedisSentinelConfiguration().master(master);
        for (var node : nodes.split(",")) {
            int split = node.lastIndexOf(':');
            if (split < 1) {
                throw new IllegalArgumentException("Sentinel nodes must use host:port");
            }
            sentinel.sentinel(
                    node.substring(0, split).strip(),
                    Integer.parseInt(node.substring(split + 1).strip()));
        }
        sentinel.setPassword(RedisPassword.of(password));
        sentinel.setSentinelPassword(RedisPassword.of(password));
        var client =
                LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofMillis(500))
                        .shutdownTimeout(Duration.ofMillis(100))
                        .build();
        return new LettuceConnectionFactory(sentinel, client);
    }
}
