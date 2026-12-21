package io.github.kiravideo.video;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record CatalogQuery(Long before, String keyword, boolean captionsOnly) {
    public CatalogQuery {
        keyword = keyword.strip();
        if ((before != null && before < 1) || keyword.length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页游标无效或关键词超过 120 个字符");
        }
    }
}
