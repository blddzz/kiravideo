package io.github.kiravideo.video;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.video.cache.CatalogResponses;
import io.github.kiravideo.video.cache.PublicVideoDetails;
import io.github.kiravideo.video.cache.PublicVideoDetails.Draft;
import io.github.kiravideo.video.cache.PublicVideoDetails.Lookup;
import io.github.kiravideo.video.cache.PublicVideoDetails.Published;
import io.github.kiravideo.video.cache.PublicVideoDetails.Status;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Profile("!worker")
public class VideoQueryService {
    private final VideoMapper videos;
    private final VideoAccess access;
    private final VideoViews views;
    private final VideoReadQueries readQueries;
    private final VideoAiReadiness readiness;
    private final PublicVideoDetails details;
    private final CatalogResponses catalog;
    private final PrimaryReads primary;

    VideoQueryService(
            VideoMapper videos,
            VideoAccess access,
            VideoViews views,
            VideoReadQueries readQueries,
            VideoAiReadiness readiness,
            PublicVideoDetails details,
            CatalogResponses catalog,
            PrimaryReads primary) {
        this.videos = videos;
        this.access = access;
        this.views = views;
        this.readQueries = readQueries;
        this.readiness = readiness;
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
        return switch (resolve(id, viewerId)) {
            case Resolved.Cached cached -> cached.snapshot().view();
            case Resolved.Live live -> views.from(live.video());
        };
    }

    public ReadableVideo readable(long id, Long viewerId) {
        return switch (resolve(id, viewerId)) {
            case Resolved.Cached cached -> ReadableVideo.fromSnapshot(cached.snapshot());
            case Resolved.Live live -> ReadableVideo.fromLive(live.video());
        };
    }

    private Resolved resolve(long id, Long viewerId) {
        access.admit(id);
        var result = details.get(id, viewerId == null, () -> loadPublic(id));
        if (result instanceof Published published
                && (viewerId == null || viewerId != published.snapshot().view().authorId())) {
            return new Resolved.Cached(published.snapshot());
        }
        if (result == Status.MISSING
                || result instanceof Draft draft
                        && (viewerId == null || viewerId != draft.authorId())) {
            throw VideoAccess.notFound();
        }
        // Authors and cache bypasses always go through current access checks.
        return new Resolved.Live(access.requireVisibleAfterAdmission(id, viewerId));
    }

    private Lookup loadPublic(long id) {
        var loaded =
                primary.read(
                        "visibility",
                        () ->
                                readQueries.publicSnapshot(
                                        id, readiness.enabled(), readiness.questionsAvailable()));
        if (loaded.isEmpty()) {
            access.rememberMissing(id);
            return Status.MISSING;
        }
        return switch (loaded.get()) {
            case VideoReadQueries.SnapshotLookup.DraftRow draft -> new Draft(draft.authorId());
            case VideoReadQueries.SnapshotLookup.PublishedRow published ->
                    new Published(published.snapshot());
        };
    }

    private sealed interface Resolved {
        record Cached(PublicVideoSnapshot snapshot) implements Resolved {}

        record Live(VideoRow video) implements Resolved {}
    }
}
