package io.github.kiravideo.infra.cache;

import com.github.benmanes.caffeine.cache.Cache;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Domain-agnostic coalesced read-through coordinator combining optional L1 lookup/store, local
 * {@link SingleFlight} coalescing, Redis L2 reads with distributed {@code SET NX} locking and Lua
 * owner-token unlock, and {@link RedisReadCircuit} fallback handling.
 */
public final class CoalescedRedisReadCache<V> {
    private static final Duration DEFAULT_LOCK_TTL = Duration.ofSeconds(2);
    private static final Duration DEFAULT_RETRY_DELAY = Duration.ofMillis(15);
    private static final Duration DEFAULT_SINGLE_FLIGHT_TIMEOUT = Duration.ofMillis(200);
    private static final DefaultRedisScript<Long> UNLOCK =
            new DefaultRedisScript<>(
                    """
                    if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
                    return 0
                    """,
                    Long.class);

    private final StringRedisTemplate redis;
    private final RedisReadCircuit circuit;
    private final Duration lockTtl;
    private final int maxLockAttempts;
    private final Duration retryDelay;
    private final Supplier<String> tokenSupplier;
    private final Supplier<? extends RuntimeException> busyException;
    private final Consumer<Outcome> outcomes;
    private final SingleFlight<V> flights;

    public CoalescedRedisReadCache(
            StringRedisTemplate redis,
            RedisReadCircuit circuit,
            int maxLockAttempts,
            Supplier<? extends RuntimeException> busyException,
            Consumer<Outcome> outcomes) {
        this(
                redis,
                circuit,
                DEFAULT_LOCK_TTL,
                maxLockAttempts,
                DEFAULT_RETRY_DELAY,
                DEFAULT_SINGLE_FLIGHT_TIMEOUT,
                () -> UUID.randomUUID().toString(),
                busyException,
                outcomes);
    }

    public CoalescedRedisReadCache(
            StringRedisTemplate redis,
            RedisReadCircuit circuit,
            Duration lockTtl,
            int maxLockAttempts,
            Duration retryDelay,
            Duration singleFlightTimeout,
            Supplier<String> tokenSupplier,
            Supplier<? extends RuntimeException> busyException,
            Consumer<Outcome> outcomes) {
        if (maxLockAttempts < 1) {
            throw new IllegalArgumentException("maxLockAttempts must be >= 1");
        }
        this.redis = Objects.requireNonNull(redis, "redis");
        this.circuit = Objects.requireNonNull(circuit, "circuit");
        this.lockTtl = Objects.requireNonNull(lockTtl, "lockTtl");
        this.maxLockAttempts = maxLockAttempts;
        this.retryDelay = Objects.requireNonNull(retryDelay, "retryDelay");
        this.tokenSupplier = Objects.requireNonNull(tokenSupplier, "tokenSupplier");
        this.busyException = Objects.requireNonNull(busyException, "busyException");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.flights =
                new SingleFlight<>(
                        () -> record(Outcome.COALESCED), busyException, singleFlightTimeout);
    }

    public V get(Request<V> request) {
        if (!request.requireRedis()) {
            V localValue = request.local().get();
            if (localValue != null) {
                record(Outcome.L1_HIT);
                return localValue;
            }
        }
        try {
            String flightKey =
                    request.requireRedis() ? request.flightKey() + ":warm" : request.flightKey();
            return flights.get(flightKey, () -> readThroughRedis(request));
        } catch (RedisReadCircuit.Unavailable unavailable) {
            if (request.requireRedis()) {
                throw unavailable;
            }
            record(Outcome.FALLBACK);
            return flights.get(
                    "fallback:" + request.flightKey(),
                    () -> {
                        record(Outcome.LOAD);
                        Loaded<V> loaded = request.loader().get();
                        loaded.localStore().run();
                        return loaded.value();
                    });
        }
    }

    public void put(
            String redisKey,
            String redisValue,
            Duration ttl,
            Runnable localStore,
            boolean requireRedis) {
        try {
            circuit.call(
                    () -> {
                        redis.opsForValue().set(redisKey, redisValue, ttl);
                        return true;
                    });
        } catch (RedisReadCircuit.Unavailable unavailable) {
            record(Outcome.WRITE_UNAVAILABLE);
            if (requireRedis) {
                throw unavailable;
            }
        }
        localStore.run();
    }

    private V readThroughRedis(Request<V> request) {
        if (!request.requireRedis()) {
            // A previous flight may have populated L1 before this flight started.
            V localValue = request.local().get();
            if (localValue != null) {
                record(Outcome.L1_HIT);
                return localValue;
            }
        }
        V cached = readRedis(request);
        if (cached != null) {
            record(Outcome.L2_HIT);
            return cached;
        }
        return rebuild(request);
    }

    private V rebuild(Request<V> request) {
        String lockKey = request.redisKey() + ":lock";
        String token = tokenSupplier.get();
        for (int attempt = 0; attempt < maxLockAttempts; attempt++) {
            boolean owned =
                    Boolean.TRUE.equals(
                            circuit.call(
                                    () ->
                                            redis.opsForValue()
                                                    .setIfAbsent(lockKey, token, lockTtl)));
            if (owned) {
                try {
                    V filled = readRedis(request);
                    if (filled != null) {
                        record(Outcome.SHARED);
                        return filled;
                    }
                    record(Outcome.LOAD);
                    Loaded<V> loaded = request.loader().get();
                    if (loaded.superseded()) {
                        record(Outcome.SUPERSEDED);
                    } else {
                        put(
                                request.redisKey(),
                                loaded.redisValue(),
                                loaded.redisTtl(),
                                loaded.localStore(),
                                request.requireRedis());
                    }
                    return loaded.value();
                } finally {
                    try {
                        circuit.call(() -> redis.execute(UNLOCK, List.of(lockKey), token));
                    } catch (RedisReadCircuit.Unavailable unavailable) {
                        /* token lock also expires */
                    }
                }
            }
            if (attempt + 1 < maxLockAttempts) {
                if (!retryDelay.isZero()) {
                    try {
                        Thread.sleep(retryDelay.toMillis());
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw busyException.get();
                    }
                }
                V filled = readRedis(request);
                if (filled != null) {
                    record(Outcome.SHARED);
                    return filled;
                }
            }
        }
        record(Outcome.BUSY);
        throw busyException.get();
    }

    private V readRedis(Request<V> request) {
        String raw = circuit.call(() -> redis.opsForValue().get(request.redisKey()));
        if (raw == null) {
            return null;
        }
        Decoded<V> decoded = request.decoder().apply(raw);
        return switch (decoded.status()) {
            case HIT -> {
                request.local().put(decoded.value());
                yield decoded.value();
            }
            case MISS -> null;
            case CORRUPT -> {
                if (decoded.deleteKey()) {
                    circuit.call(() -> redis.delete(request.redisKey()));
                }
                record(Outcome.CORRUPT);
                yield null;
            }
        };
    }

    private void record(Outcome outcome) {
        outcomes.accept(outcome);
    }

    public enum Outcome {
        L1_HIT,
        L2_HIT,
        COALESCED,
        SHARED,
        LOAD,
        CORRUPT,
        SUPERSEDED,
        BUSY,
        FALLBACK,
        WRITE_UNAVAILABLE
    }

    public record Decoded<V>(Status status, V value, boolean deleteKey) {
        public enum Status {
            HIT,
            MISS,
            CORRUPT
        }

        public static <V> Decoded<V> hit(V value) {
            return new Decoded<>(Status.HIT, Objects.requireNonNull(value, "value"), false);
        }

        public static <V> Decoded<V> miss() {
            return new Decoded<>(Status.MISS, null, false);
        }

        public static <V> Decoded<V> corrupt(boolean deleteKey) {
            return new Decoded<>(Status.CORRUPT, null, deleteKey);
        }
    }

    public record Loaded<V>(
            V value,
            String redisValue,
            Duration redisTtl,
            boolean superseded,
            Runnable localStore) {
        public Loaded {
            Objects.requireNonNull(localStore, "localStore");
        }

        public static <V> Loaded<V> cacheable(
                V value, String redisValue, Duration redisTtl, Runnable localStore) {
            return new Loaded<>(
                    value,
                    Objects.requireNonNull(redisValue, "redisValue"),
                    Objects.requireNonNull(redisTtl, "redisTtl"),
                    false,
                    localStore);
        }

        public static <V> Loaded<V> cacheable(V value, String redisValue, Duration redisTtl) {
            return cacheable(value, redisValue, redisTtl, () -> {});
        }

        public static <V> Loaded<V> superseded(V value, Runnable fallbackLocalStore) {
            return new Loaded<>(value, null, null, true, fallbackLocalStore);
        }
    }

    public interface LocalEntry<V> {
        V get();

        void put(V value);

        static <V> LocalEntry<V> none() {
            return new LocalEntry<>() {
                @Override
                public V get() {
                    return null;
                }

                @Override
                public void put(V value) {}
            };
        }

        static <V> LocalEntry<V> of(Supplier<V> reader, Consumer<V> writer) {
            Objects.requireNonNull(reader, "reader");
            Objects.requireNonNull(writer, "writer");
            return new LocalEntry<>() {
                @Override
                public V get() {
                    return reader.get();
                }

                @Override
                public void put(V value) {
                    writer.accept(value);
                }
            };
        }

        static <K, V> LocalEntry<V> of(Cache<K, V> cache, K key) {
            Objects.requireNonNull(cache, "cache");
            Objects.requireNonNull(key, "key");
            return of(() -> cache.getIfPresent(key), value -> cache.put(key, value));
        }
    }

    public record Request<V>(
            String redisKey,
            String flightKey,
            boolean requireRedis,
            LocalEntry<V> local,
            Function<String, Decoded<V>> decoder,
            Supplier<Loaded<V>> loader) {
        public Request {
            Objects.requireNonNull(redisKey, "redisKey");
            Objects.requireNonNull(flightKey, "flightKey");
            Objects.requireNonNull(local, "local");
            Objects.requireNonNull(decoder, "decoder");
            Objects.requireNonNull(loader, "loader");
        }
    }
}
