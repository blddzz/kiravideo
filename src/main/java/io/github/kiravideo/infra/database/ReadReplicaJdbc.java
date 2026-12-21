package io.github.kiravideo.infra.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * Domain-agnostic read-replica JDBC adapter with a private Hikari pool (NOT a Spring DataSource
 * bean) and a 3-second failure circuit breaker.
 */
@Component
@Profile("!worker")
@ConditionalOnProperty(prefix = "kiravideo.features", name = "read-replica", havingValue = "true")
public final class ReadReplicaJdbc implements DisposableBean {
    private static final long COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final JdbcClient jdbc;
    private final LongSupplier nanoClock;
    private final AutoCloseable onDestroy;
    private final AtomicLong retryAfter = new AtomicLong();

    @Autowired
    public ReadReplicaJdbc(
            @Value("${kiravideo.read-replica.url:${MYSQL_REPLICA_URL:}}") String url,
            @Value("${kiravideo.read-replica.username:${MYSQL_REPLICA_USER:kiravideo_read}}")
                    String username,
            @Value("${kiravideo.read-replica.password:${MYSQL_REPLICA_PASSWORD:}}")
                    String password) {
        this(new HikariDataSource(poolConfig(url, username, password)));
    }

    private ReadReplicaJdbc(HikariDataSource pool) {
        this(JdbcClient.create(pool), System::nanoTime, pool);
    }

    ReadReplicaJdbc(JdbcClient jdbc, LongSupplier nanoClock, AutoCloseable onDestroy) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.onDestroy = Objects.requireNonNull(onDestroy, "onDestroy");
    }

    public <T> Optional<T> query(Function<JdbcClient, T> action) {
        return query(action, null);
    }

    public <T> Optional<T> query(Function<JdbcClient, T> action, Runnable onUnavailable) {
        long retryAt = retryAfter.get();
        if (retryAt != 0 && nanoClock.getAsLong() - retryAt < 0) {
            return Optional.empty();
        }
        try {
            T result = action.apply(jdbc);
            if (retryAt != 0) {
                retryAfter.compareAndSet(retryAt, 0);
            }
            return Optional.ofNullable(result);
        } catch (DataAccessException unavailable) {
            long next = nanoClock.getAsLong() + COOLDOWN_NANOS;
            retryAfter.set(next == 0 ? 1L : next);
            if (onUnavailable != null) {
                onUnavailable.run();
            }
            return Optional.empty();
        }
    }

    @Override
    public void destroy() throws Exception {
        onDestroy.close();
    }

    static HikariConfig poolConfig(String url, String username, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName("public-read-replica");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setReadOnly(true);
        config.setConnectionTimeout(1000);
        config.setValidationTimeout(500);
        config.setInitializationFailTimeout(-1);
        config.setConnectionInitSql("SET SESSION max_execution_time = 1000");
        config.addDataSourceProperty("connectTimeout", "1000");
        config.addDataSourceProperty("socketTimeout", "1000");
        return config;
    }
}
