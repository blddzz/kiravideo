package io.github.kiravideo.video;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.video.cache.CatalogResponses;
import io.github.kiravideo.video.cache.PublicVideoDetails;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Profile("!worker")
public class VideoQueryService {
    private final VideoMapper videos;
    private final VideoAccess access;
    private final VideoViews views;
    private final PublicVideoDetails details;
    private final CatalogResponses catalog;
    private final PrimaryReads primary;

    VideoQueryService(
            VideoMapper videos,
            VideoAccess access,
            VideoViews views,
            PublicVideoDetails details,
            CatalogResponses catalog,
            PrimaryReads primary) {
        this.videos = videos;
        this.access = access;
        this.views = views;
        this.details = details;
        this.catalog = catalog;
        this.primary = primary;
    }

    byte[] catalogJson(Long before, String keyword, boolean captionsOnly, boolean paged) {
        return catalog.response(new CatalogQuery(before, keyword, captionsOnly), paged);
    }

    List<VideoView> owned(long userId) {
        var query =
                new QueryWrapper<VideoRow>()
                        .eq("author_id", userId)
                        .isNull("deleted_at")
                        .orderByDesc("id");
        return primary.read("owned", () -> videos.selectList(query)).stream()
                .map(views::from)
                .toList();
    }

    public VideoView detail(long id, Long viewerId) {
        access.admit(id);
        return details.get(
                id,
                viewerId,
                viewer -> views.from(access.requireVisibleAfterAdmission(id, viewer)));
    }
}
