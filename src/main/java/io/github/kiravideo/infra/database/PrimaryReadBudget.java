package io.github.kiravideo.infra.database;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/** Admission for individual, degradable primary SQL reads, never for Redis/storage/network work. */
@Component
@Profile("!worker")
public final class PrimaryReadBudget implements PrimaryReads {
    private final SqlPermitPool pool;

    public PrimaryReadBudget(
            MeterRegistry meters,
            @Value("${kiravideo.database.read-concurrency:6}") int concurrency,
            @Value("${spring.datasource.hikari.maximum-pool-size:10}") int poolSize) {
        SqlPermitPool.validateBudget(concurrency, poolSize);
        this.pool =
                new SqlPermitPool(meters, "kiravideo.database.read", concurrency, Overloaded::new);
    }

    @Override
    public <T> T read(String kind, Supplier<T> sql) {
        // An existing write transaction already owns its connection. Waiting for a read permit here
        // could deadlock against reads waiting for that transaction's connection/row lock.
        return pool.execute(kind, sql);
    }

    public static final class Overloaded extends SqlPermitPool.Overloaded {
        public Overloaded() {
            super("数据库读取繁忙，请稍后重试");
        }
    }
}
