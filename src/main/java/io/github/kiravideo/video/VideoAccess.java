package io.github.kiravideo.video;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.video.cache.VideoIdAdmission;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class VideoAccess {

    private final VideoMapper videos;
    private final VideoLocks locks;
    private final PrimaryReads reads;
    private final VideoIdAdmission bloom;

    VideoAccess(VideoMapper videos, VideoLocks locks, PrimaryReads reads, VideoIdAdmission bloom) {
        this.videos = videos;
        this.locks = locks;
        this.reads = reads;
        this.bloom = bloom;
    }

    public VideoRow requireVisible(long videoId, Long viewerId) {
        admit(videoId);
        return requireVisibleAfterAdmission(videoId, viewerId);
    }

    VideoRow requireVisibleAfterAdmission(long videoId, Long viewerId) {
        var video = activeSnapshotAfterAdmission(videoId);
        if ("PUBLISHED".equals(video.status())
                || viewerId != null && video.authorId() == viewerId) {
            return video;
        }
        throw notFound();
    }

    /** Internal fan-out snapshot only. Every subscriber must still be authorized by its caller. */
    public VideoRow activeSnapshot(long videoId) {
        admit(videoId);
        return activeSnapshotAfterAdmission(videoId);
    }

    void admit(long videoId) {
        bloom.requirePossible(videoId);
    }

    private VideoRow activeSnapshotAfterAdmission(long videoId) {
        var video = reads.read("visibility", () -> videos.selectById(videoId));
        if (video == null || video.deletedAt() != null) {
            rememberMissing(videoId);
        }
        return requireActive(video);
    }

    public void rememberMissing(long videoId) {
        bloom.rememberMissing(videoId);
    }

    public VideoRow requireOwned(long videoId, long userId) {
        return checkOwner(activeSnapshot(videoId), userId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public VideoRow lockOwned(long videoId, long userId) {
        return checkOwner(locks.lockActive(videoId), userId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public VideoRow lockActive(long videoId) {
        return locks.lockActive(videoId);
    }

    private static VideoRow requireActive(VideoRow video) {
        if (video == null || video.deletedAt() != null) {
            throw notFound();
        }
        return video;
    }

    private static VideoRow checkOwner(VideoRow video, long userId) {
        if (video.authorId() != userId) {
            throw notFound();
        }
        return video;
    }

    public static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "视频不存在或无权访问");
    }
}
