package io.github.kiravideo.upload;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStringCommands.SetOption;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

@Component
@Profile("!worker")
@ConditionalOnProperty(
        prefix = "kiravideo.features",
        name = "upload-progress",
        havingValue = "true")
class UploadProgressBitmap implements UploadProgressCache {

    private static final Duration MAX_AGE = Duration.ofSeconds(10);
    private final StringRedisTemplate redis;

    UploadProgressBitmap(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public byte[] read(UploadSession session) {
        try {
            byte[] bits =
                    redis.execute(
                            (RedisCallback<byte[]>)
                                    connection -> connection.stringCommands().get(key(session)));
            return bits != null && bits.length == Math.ceilDiv(session.partCount(), Byte.SIZE)
                    ? bits
                    : null;
        } catch (DataAccessException unavailable) {
            return null;
        }
    }

    @Override
    public void replace(UploadSession session, byte[] bits) {
        Duration remaining = Duration.between(Instant.now(), session.expiresAt());
        long ttlMillis = Math.min(MAX_AGE.toMillis(), remaining.toMillis());
        if (ttlMillis <= 0) {
            return;
        }
        try {
            // Set the full snapshot and its expiry in one Redis command.
            redis.execute(
                    (RedisCallback<Boolean>)
                            connection ->
                                    connection
                                            .stringCommands()
                                            .set(
                                                    key(session),
                                                    bits,
                                                    Expiration.milliseconds(ttlMillis),
                                                    SetOption.UPSERT));
        } catch (DataAccessException unavailable) {
            // Progress remains available from the object store.
        }
    }

    private static byte[] key(UploadSession session) {
        return ("kiravideo:upload:progress:" + session.objectKey())
                .getBytes(StandardCharsets.UTF_8);
    }
}
