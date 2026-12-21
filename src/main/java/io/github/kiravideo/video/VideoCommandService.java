package io.github.kiravideo.video;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;

import io.github.kiravideo.infra.database.CriticalWrites;
import io.github.kiravideo.video.cache.VideoIdAdmission;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("!worker")
public class VideoCommandService {
    private static final String DRAFT = "DRAFT";
    private static final String PUBLISHED = "PUBLISHED";

    private final VideoMapper videos;
    private final VideoAccess access;
    private final VideoViews views;
    private final VideoCustomCoverMapper covers;
    private final CriticalWrites writes;
    private final VideoIdAdmission admission;
    private final ApplicationEventPublisher events;

    VideoCommandService(
            VideoMapper videos,
            VideoAccess access,
            VideoViews views,
            VideoCustomCoverMapper covers,
            CriticalWrites writes,
            VideoIdAdmission admission,
            ApplicationEventPublisher events) {
        this.videos = videos;
        this.access = access;
        this.views = views;
        this.covers = covers;
        this.writes = writes;
        this.admission = admission;
        this.events = events;
    }

    public VideoView create(long userId, String title, String description, byte[] cover) {
        return writes.transaction(
                "video-create",
                () -> {
                    VideoRow video = new VideoRow();
                    video.authorId = userId;
                    video.title = validTitle(title);
                    video.description = description == null ? "" : validDescription(description);
                    // Shared until this create commits/rolls back. Redis is never called while
                    // holding this barrier.
                    admission.fenceCreation();
                    videos.insert(video);
                    if (cover != null) {
                        var custom = new VideoCustomCoverRow();
                        custom.videoId = video.id;
                        custom.jpeg = cover;
                        covers.insert(custom);
                    }
                    return views.from(videos.selectById(video.id));
                });
    }

    public VideoView edit(long id, long userId, String title, String description) {
        return writes.transaction(
                "video-edit",
                () -> {
                    var video = access.lockOwned(id, userId);
                    if (title == null && description == null) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供要修改的标题或简介");
                    }
                    String nextTitle = title == null ? video.title() : validTitle(title);
                    String nextDescription =
                            description == null
                                    ? video.description()
                                    : validDescription(description);
                    if (java.util.Objects.equals(video.title(), nextTitle)
                            && java.util.Objects.equals(video.description(), nextDescription)) {
                        return views.from(video);
                    }
                    var update = updateFor(id);
                    if (title != null) {
                        update.set("title", nextTitle);
                    }
                    if (description != null) {
                        update.set("description", nextDescription);
                    }
                    videos.update(update);
                    if (PUBLISHED.equals(video.status())) {
                        events.publishEvent(new VideoCatalogChanged(id));
                    }
                    return views.from(videos.selectById(id));
                });
    }

    public VideoView changePublication(long id, long userId, boolean publish) {
        return writes.transaction(
                "video-publish",
                () -> {
                    VideoRow video = access.lockOwned(id, userId);
                    if (publish && video.hlsPrefix() == null) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "视频转码尚未完成");
                    }
                    String status = publish ? PUBLISHED : DRAFT;
                    if (status.equals(video.status())) {
                        return views.from(video);
                    }
                    videos.update(updateFor(id).set("status", status));
                    events.publishEvent(new VideoVisibilityChanged(id));
                    events.publishEvent(new VideoCatalogChanged(id));
                    return views.from(videos.selectById(id));
                });
    }

    public void delete(long id, long userId) {
        writes.transaction(
                "video-delete",
                () -> {
                    var video = access.lockOwned(id, userId);
                    videos.update(updateFor(id).setSql("deleted_at = CURRENT_TIMESTAMP(6)"));
                    covers.deleteById(id);
                    events.publishEvent(new VideoDeleted(id));
                    events.publishEvent(new VideoVisibilityChanged(id));
                    if (PUBLISHED.equals(video.status())) {
                        events.publishEvent(new VideoCatalogChanged(id));
                    }
                });
    }

    private static UpdateWrapper<VideoRow> updateFor(long id) {
        return new UpdateWrapper<VideoRow>().eq("id", id);
    }

    private static String validTitle(String title) {
        if (title == null || title.isBlank() || title.strip().length() > 120) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "标题须为 1–120 个字符");
        }
        return title.strip();
    }

    private static String validDescription(String description) {
        if (description.length() > 4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "简介最多 4000 个字符");
        }
        return description;
    }
}
