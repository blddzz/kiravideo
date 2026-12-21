package io.github.kiravideo.video.cache;

import io.github.kiravideo.video.CatalogQuery;

public interface CatalogResponses {
    byte[] response(CatalogQuery query, boolean paged);
}
