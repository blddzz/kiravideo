package io.github.kiravideo.infra.redis;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SubscriptionMode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

@Configuration(proxyBeanMethods = false)
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-bloom", havingValue = "true")
@EnableConfigurationProperties(VideoBloomSettings.class)
class VideoBloomConfiguration {
    @Bean(name = "videoBloomRedisson", destroyMethod = "shutdown")
    RedissonClient videoBloomRedisson(
            Environment environment,
            @Value("${spring.data.redis.host:127.0.0.1}") String host,
            @Value("${spring.data.redis.port:6379}") int port,
            @Value("${spring.data.redis.password:}") String password,
            @Value("${spring.data.redis.username:}") String username) {
        var config =
                new Config()
                        .setCodec(StringCodec.INSTANCE)
                        .setThreads(2)
                        .setNettyThreads(2)
                        .setLazyInitialization(true)
                        .setCheckLockSyncedSlaves(false);
        if (environment.acceptsProfiles(Profiles.of(RedisHaConnections.CACHE_PROFILE))) {
            String cachePassword = environment.getProperty("kiravideo.redis-ha.cache-password", "");
            var sentinel =
                    config.useSentinelServers()
                            .setMasterName(RedisHaConnections.CACHE_MASTER)
                            .setReadMode(ReadMode.MASTER)
                            .setSubscriptionMode(SubscriptionMode.MASTER)
                            .setMasterConnectionMinimumIdleSize(1)
                            .setMasterConnectionPoolSize(4)
                            .setSlaveConnectionMinimumIdleSize(0)
                            .setSlaveConnectionPoolSize(2)
                            .setSubscriptionConnectionMinimumIdleSize(0)
                            .setSubscriptionConnectionPoolSize(1)
                            .setConnectTimeout(500)
                            .setTimeout(500)
                            .setRetryAttempts(0);
            for (String node :
                    environment.getRequiredProperty("kiravideo.redis-ha.cache-nodes").split(",")) {
                sentinel.addSentinelAddress("redis://" + node.strip());
            }
            if (!cachePassword.isEmpty()) {
                sentinel.setPassword(cachePassword).setSentinelPassword(cachePassword);
            }
        } else {
            var single =
                    config.useSingleServer()
                            .setAddress("redis://" + host + ":" + port)
                            .setConnectionMinimumIdleSize(1)
                            .setConnectionPoolSize(4)
                            .setSubscriptionConnectionMinimumIdleSize(0)
                            .setSubscriptionConnectionPoolSize(1)
                            .setConnectTimeout(500)
                            .setTimeout(500)
                            .setRetryAttempts(0);
            if (!password.isEmpty()) {
                single.setPassword(password);
            }
            if (!username.isEmpty()) {
                single.setUsername(username);
            }
        }
        return Redisson.create(config);
    }
}
