package io.github.kiravideo.video;

import java.util.List;

public record CatalogPage(List<VideoView> items, Long nextCursor) {
    public static final int SIZE = 24;

    static CatalogPage fromRows(List<VideoView> rows) {
        if (rows.size() <= SIZE) {
            return new CatalogPage(rows, null);
        }
        var items = rows.subList(0, SIZE);
        return new CatalogPage(items, items.getLast().id());
    }
}
