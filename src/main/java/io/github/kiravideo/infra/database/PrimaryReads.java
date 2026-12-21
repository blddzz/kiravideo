package io.github.kiravideo.infra.database;

import java.util.function.Supplier;

public interface PrimaryReads {
    <T> T read(String kind, Supplier<T> sql);
}
