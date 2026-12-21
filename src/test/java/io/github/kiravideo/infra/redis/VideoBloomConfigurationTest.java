package io.github.kiravideo.infra.redis;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

class VideoBloomConfigurationTest {
    @Test
    void coreClientIsLazyAndHasBoundedThreadBudgets() {
        new ApplicationContextRunner()
                .withUserConfiguration(VideoBloomConfiguration.class)
                .withPropertyValues(
                        "spring.profiles.active=video-cache",
                        "kiravideo.features.video-bloom=true",
                        "spring.data.redis.host=127.0.0.1",
                        "spring.data.redis.port=1")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            var client =
                                    context.getBean("videoBloomRedisson", RedissonClient.class);
                            var config = client.getConfig();
                            assertThat(config.isLazyInitialization()).isTrue();
                            assertThat(config.getNettyThreads()).isEqualTo(2);
                            assertThat(config.getThreads()).isEqualTo(2);
                            assertThat(context.containsBean("redisConnectionFactory")).isFalse();
                        });
    }

    @Test
    void disabledFeatureDoesNotAllocateARedissonClient() {
        new ApplicationContextRunner()
                .withUserConfiguration(VideoBloomConfiguration.class)
                .withPropertyValues(
                        "spring.profiles.active=video-cache",
                        "kiravideo.features.video-bloom=false")
                .run(context -> assertThat(context).doesNotHaveBean(RedissonClient.class));
    }

    @Test
    void bloomAndLettuceShareCacheSentinelsWithoutSharedSessions() {
        new ApplicationContextRunner()
                .withUserConfiguration(VideoBloomConfiguration.class, RedisHaConnections.class)
                .withPropertyValues(
                        "spring.profiles.active=video-cache,redis-ha",
                        "kiravideo.features.video-bloom=true",
                        "kiravideo.redis-ha.cache-nodes=127.0.0.1:26379",
                        "kiravideo.redis-ha.cache-password=")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            var lettuce = context.getBean(LettuceConnectionFactory.class);
                            assertThat(lettuce.getSentinelConfiguration().getMaster().getName())
                                    .isEqualTo("kiravideo-cache");
                            assertThat(
                                            context.getBean(RedissonClient.class)
                                                    .getConfig()
                                                    .isSentinelConfig())
                                    .isTrue();
                            assertThat(context.containsBean("sessionRedisConnectionFactory"))
                                    .isFalse();
                        });
    }
}
