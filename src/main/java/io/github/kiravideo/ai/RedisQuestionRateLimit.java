package io.github.kiravideo.ai;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Profile("!worker")
@ConditionalOnProperty(
        prefix = "kiravideo.features",
        name = "question-rate-limit",
        havingValue = "true")
class RedisQuestionRateLimit implements QuestionRateLimit {

    private static final String GLOBAL_KEY = "kiravideo:ai:question-rate:global";
    private static final long MAX_EXACT_LUA_INTEGER = (1L << 53) - 1;
    private static final RedisScript<Long> CONSUME =
            RedisScript.of(new ClassPathResource("redis/question-rate-limit.lua"), Long.class);

    private final StringRedisTemplate redis;
    private final String refillMillis;
    private final String capacityMillis;

    RedisQuestionRateLimit(
            StringRedisTemplate redis,
            @Value("${kiravideo.ai.question-rate.capacity}") int capacity,
            @Value("${kiravideo.ai.question-rate.refill-ms}") long refillMillis) {
        if (capacity < 1 || refillMillis < 1) {
            throw new IllegalArgumentException(
                    "Question rate limit capacity and refill interval must be positive");
        }
        long bucketCapacity = Math.multiplyExact(capacity, refillMillis);
        if (bucketCapacity > MAX_EXACT_LUA_INTEGER) {
            throw new IllegalArgumentException("Question rate limit exceeds Lua integer precision");
        }
        this.redis = redis;
        this.refillMillis = Long.toString(refillMillis);
        this.capacityMillis = Long.toString(bucketCapacity);
    }

    @Override
    public boolean allow() {
        try {
            return Long.valueOf(1)
                    .equals(
                            redis.execute(
                                    CONSUME, List.of(GLOBAL_KEY), refillMillis, capacityMillis));
        } catch (DataAccessException unavailable) {
            // The hourly quota remains enforced by MySQL.
            return true;
        }
    }
}
