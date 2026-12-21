package io.github.kiravideo.video;

import java.util.Optional;

public interface CatalogReplica {
    Optional<CatalogPage> catalog(CatalogQuery query, boolean ai, boolean questions);
}
