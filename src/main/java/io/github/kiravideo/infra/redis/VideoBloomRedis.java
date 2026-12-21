package io.github.kiravideo.infra.redis;

import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.client.codec.StringCodec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Redis-only adapter. A negative is usable only when checked atomically with an immutable generation. */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "video-bloom", havingValue = "true")
public final class VideoBloomRedis implements VideoBloomBackend {
    private static final String GUARD =
            """
            if redis.call('GET', KEYS[3]) ~= ARGV[1] then return -1 end
            if redis.call('HGET', KEYS[2], 'size') ~= ARGV[4]
                or redis.call('HGET', KEYS[2], 'hashIterations') ~= ARGV[5] then return -1 end
            local offset = tonumber(ARGV[3])
            if redis.call('STRLEN', KEYS[1]) ~= offset + string.len(ARGV[2])
                or redis.call('GETRANGE', KEYS[1], offset, -1) ~= ARGV[2] then return -1 end
            """;
    private static final String QUERY =
            GUARD
                    + """
            if #KEYS == 4 and redis.call('GET', KEYS[4]) == '-' then return -2 end
            for i = 6, #ARGV do
                if redis.call('GETBIT', KEYS[1], tonumber(ARGV[i])) == 0 then return 0 end
            end
            return 1
            """;
    private static final String REMEMBER_MISSING =
            GUARD
                    + """
            redis.call('SET', KEYS[4], '-', 'EX', 2)
            return 1
            """;
    private static final String PUBLISH =
            """
            if (redis.call('GET', KEYS[3]) or '') ~= ARGV[1] then return 0 end
            if redis.call('HGET', KEYS[2], 'size') ~= ARGV[4]
                or redis.call('HGET', KEYS[2], 'hashIterations') ~= ARGV[5] then return 0 end
            local image = redis.call('GET', KEYS[1])
            if not image or redis.sha1hex(image) ~= ARGV[3] then return 0 end
            redis.call('EXPIRE', KEYS[1], 3600)
            redis.call('EXPIRE', KEYS[2], 3600)
            redis.call('SET', KEYS[3], ARGV[2], 'EX', 3600)
            if #KEYS == 5 then
                redis.call('EXPIRE', KEYS[4], 60)
                redis.call('EXPIRE', KEYS[5], 60)
            end
            return 1
            """;
    private final RedissonClient client;
    private final JsonMapper json;
    private final VideoBloomSettings settings;

    VideoBloomRedis(
            @Qualifier("videoBloomRedisson") RedissonClient client,
            JsonMapper json,
            VideoBloomSettings settings) {
        this.client = client;
        this.json = json;
        this.settings = settings;
    }

    static String scope(String namespace) {
        return "kiravideo:video:bloom:v1:{" + UUID.fromString(namespace) + "}";
    }

    static String activeKey(String namespace) {
        return scope(namespace) + ":active";
    }

    public static String missingKey(String namespace, long id) {
        return scope(namespace) + ":missing:" + id;
    }

    private RLock buildLock(String namespace) {
        return client.getLock(scope(namespace) + ":builder");
    }

    @Override
    public boolean withBuildLock(String namespace, Duration lease, Runnable work) {
        if (lease == null || lease.isZero() || lease.isNegative()) {
            throw new IllegalArgumentException("Bloom build lock lease must be positive");
        }
        RLock lock = buildLock(namespace);
        boolean locked = false;
        try {
            if (!lock.tryLock(0, lease.toMillis(), TimeUnit.MILLISECONDS)) {
                return false;
            }
            locked = true;
            work.run();
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (locked) {
                try {
                    lock.unlock();
                } catch (RuntimeException ignored) {
                    /* Advisory only: generation CAS and checksum enforce publication safety. */
                }
            }
        }
    }

    @Override
    public Active active(String namespace) {
        String raw = readActiveManifest(namespace);
        Manifest manifest = parse(raw, namespace);
        return manifest == null ? null : new Active(raw, manifest);
    }

    private String readActiveManifest(String namespace) {
        return client.<String>getBucket(activeKey(namespace), StringCodec.INSTANCE).get();
    }

    private Manifest parse(String raw, String namespace) {
        try {
            if (raw == null || raw.length() > 2048) {
                return null;
            }
            var value = json.readValue(raw, Manifest.class);
            if (!namespace.equals(value.namespace())
                    || !VideoBloomLayout.VERSION.equals(value.layout())
                    || !value.name()
                            .equals(scope(namespace) + ":g:" + UUID.fromString(value.marker()))
                    || value.upperId() < 1
                    || value.bits() < 1
                    || value.iterations() < 1
                    || value.iterations() > 64
                    || VideoBloomLayout.offset(value.bits()) + 36L > settings.maxBitmapBytes()
                    || value.builtAt() <= 0) {
                return null;
            }
            return value;
        } catch (RuntimeException corrupt) {
            return null;
        }
    }

    @Override
    public Probe probe(Generation generation, long videoId) {
        if (videoId < 1) {
            throw new IllegalArgumentException("Video ID must be positive");
        }
        if (generation == null) {
            return Probe.UNTRUSTED;
        }
        return switch (query(asActive(generation), videoId)) {
            case 1 -> Probe.POSSIBLE;
            case 0 -> Probe.DEFINITELY_MISSING;
            case -2 -> Probe.NEGATIVE_CACHED;
            default -> Probe.UNTRUSTED;
        };
    }

    @Override
    public boolean isGenerationHealthy(Generation generation) {
        if (generation == null) {
            return false;
        }
        return query(asActive(generation), 0) == 1;
    }

    public int query(Active active, long id) {
        if (active == null) {
            return -1;
        }
        Manifest generation = active.manifest();
        var arguments = new ArrayList<Object>();
        arguments.add(active.raw());
        arguments.add(generation.marker());
        arguments.add(VideoBloomLayout.offset(generation.bits()));
        arguments.add(generation.bits());
        arguments.add(generation.iterations());
        if (id > 0) {
            for (long position :
                    VideoBloomLayout.positions(
                            Long.toString(id), generation.bits(), generation.iterations())) {
                arguments.add(position);
            }
        }
        var keys =
                new ArrayList<Object>(
                        List.of(
                                generation.name(),
                                generation.configName(),
                                activeKey(generation.namespace())));
        if (id > 0) {
            keys.add(missingKey(generation.namespace(), id));
        }
        Long answer =
                client.getScript(StringCodec.INSTANCE)
                        .eval(
                                RScript.Mode.READ_WRITE,
                                QUERY,
                                RScript.ReturnType.LONG,
                                keys,
                                arguments.toArray());
        return answer.intValue();
    }

    @Override
    public boolean rememberMissing(Generation generation, long videoId) {
        if (generation == null) {
            return false;
        }
        return rememberMissing(asActive(generation), videoId);
    }

    public boolean rememberMissing(Active active, long id) {
        var generation = active.manifest();
        Long stored =
                client.getScript(StringCodec.INSTANCE)
                        .eval(
                                RScript.Mode.READ_WRITE,
                                REMEMBER_MISSING,
                                RScript.ReturnType.LONG,
                                List.of(
                                        generation.name(),
                                        generation.configName(),
                                        activeKey(generation.namespace()),
                                        missingKey(generation.namespace(), id)),
                                active.raw(),
                                generation.marker(),
                                VideoBloomLayout.offset(generation.bits()),
                                generation.bits(),
                                generation.iterations());
        return stored == 1;
    }

    @Override
    public BuildSession beginBuild(String namespace, long upperId) {
        return begin(namespace, upperId);
    }

    public Stage begin(String namespace, long upperId) {
        String marker = UUID.randomUUID().toString();
        String name = scope(namespace) + ":g:" + marker;
        RBloomFilter<String> filter = client.getBloomFilter(name, StringCodec.INSTANCE);
        try {
            if (!filter.tryInit(settings.capacity(), settings.falseProbability())) {
                throw new IllegalStateException("Bloom generation collision");
            }
            client.getBucket(name + ":config").expire(Duration.ofMinutes(10));
            long bits = filter.getSize();
            int iterations = filter.getHashIterations();
            if (bits < 1
                    || VideoBloomLayout.offset(bits) + 36 > settings.maxBitmapBytes()
                    || iterations < 1
                    || iterations > 64) {
                throw new IllegalStateException("Bloom layout exceeds memory budget");
            }
            var manifest =
                    new Manifest(
                            VideoBloomLayout.VERSION,
                            namespace,
                            name,
                            marker,
                            upperId,
                            bits,
                            iterations,
                            System.currentTimeMillis());
            byte[] image = VideoBloomLayout.image(bits, marker);
            client.<byte[]>getBucket(name, ByteArrayCodec.INSTANCE)
                    .set(image, Duration.ofMinutes(10));
            return new Stage(filter, manifest, image);
        } catch (RuntimeException failure) {
            try {
                client.getBucket(name + ":config").expire(Duration.ofMinutes(10));
            } catch (RuntimeException ignored) {
                /* failed Redis writes can have an uncertain outcome */
            }
            throw failure;
        }
    }

    public void add(Stage stage, List<Long> ids) {
        stage.add(ids);
    }

    @Override
    public boolean publish(BuildSession session, Generation previous) {
        if (!(session instanceof Stage stage)) {
            throw new IllegalArgumentException("Unsupported Bloom build session");
        }
        Active previousActive = previous == null ? null : asActive(previous);
        return publish(stage, previousActive);
    }

    public boolean publish(Stage stage, Active previous) {
        Manifest generation = stage.manifest();
        String expected;
        if (previous == null) {
            // The public seam hides malformed manifests. Compare against the observed raw value
            // so a concurrently published valid generation still wins the CAS.
            expected = readActiveManifest(generation.namespace());
            if (parse(expected, generation.namespace()) != null) {
                return false;
            }
        } else {
            expected = previous.raw();
        }
        var keys =
                new ArrayList<Object>(
                        List.of(
                                generation.name(),
                                generation.configName(),
                                activeKey(generation.namespace())));
        if (previous != null) {
            keys.add(previous.manifest().name());
            keys.add(previous.manifest().configName());
        }
        Long result =
                client.getScript(StringCodec.INSTANCE)
                        .eval(
                                RScript.Mode.READ_WRITE,
                                PUBLISH,
                                RScript.ReturnType.LONG,
                                keys,
                                expected == null ? "" : expected,
                                json.writeValueAsString(generation),
                                VideoBloomLayout.checksum(stage.image()),
                                generation.bits(),
                                generation.iterations());
        return result == 1;
    }

    private static Active asActive(Generation generation) {
        if (generation instanceof Active active) {
            return active;
        }
        throw new IllegalArgumentException("Unsupported Bloom generation");
    }

    public record Active(String raw, Manifest manifest) implements VideoBloomBackend.Generation {
        @Override
        public String namespace() {
            return manifest.namespace();
        }

        @Override
        public long upperId() {
            return manifest.upperId();
        }

        @Override
        public long builtAt() {
            return manifest.builtAt();
        }
    }

    public static final class Stage implements VideoBloomBackend.BuildSession {
        private final RBloomFilter<String> filter;
        private final Manifest manifest;
        private final byte[] image;

        Stage(RBloomFilter<String> filter, Manifest manifest, byte[] image) {
            this.filter = filter;
            this.manifest = manifest;
            this.image = image;
        }

        public Manifest manifest() {
            return manifest;
        }

        @Override
        public void add(List<Long> ids) {
            var strings = ids.stream().map(String::valueOf).toList();
            filter.add(strings);
            for (String id : strings) {
                VideoBloomLayout.add(image, id, manifest.bits(), manifest.iterations());
            }
        }

        byte[] image() {
            return image;
        }
    }

    public record Manifest(
            String layout,
            String namespace,
            String name,
            String marker,
            long upperId,
            long bits,
            int iterations,
            long builtAt) {
        public String configName() {
            return name + ":config";
        }
    }
}
