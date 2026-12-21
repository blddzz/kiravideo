package io.github.kiravideo.infra.database;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** Bounded critical SQL work. Acquire before beginning a transaction and release after JDBC cleanup. */
@Component
@Profile("!worker")
public final class CriticalWrites {
    private final SqlPermitPool pool;
    private final TransactionTemplate transactions;

    public CriticalWrites(
            PlatformTransactionManager manager,
            MeterRegistry meters,
            @Value("${kiravideo.database.critical-concurrency:2}") int concurrency,
            @Value("${kiravideo.database.read-concurrency:6}") int reads,
            @Value("${spring.datasource.hikari.maximum-pool-size:10}") int poolSize) {
        SqlPermitPool.validateBudgets(reads, concurrency, poolSize);
        this.pool =
                new SqlPermitPool(
                        meters, "kiravideo.database.critical", concurrency, Overloaded::new);
        this.transactions = new TransactionTemplate(manager);
    }

    public <T> T transaction(String kind, Supplier<T> work) {
        return execute(kind, () -> transactions.execute(status -> work.get()));
    }

    public void transaction(String kind, Runnable work) {
        transaction(
                kind,
                () -> {
                    work.run();
                    return null;
                });
    }

    /** For a short autocommit statement, including a critical operation's revocation check. */
    public <T> T execute(String kind, Supplier<T> sql) {
        return pool.execute(kind, sql);
    }

    public static final class Overloaded extends SqlPermitPool.Overloaded {
        public Overloaded() {
            super("写入服务繁忙，请稍后重试");
        }
    }
}
