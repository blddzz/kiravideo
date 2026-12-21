package io.github.kiravideo.video;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/** Updates authoritative references after the caller has acquired the video lock and validated its lease. */
@Service
public class VideoArtifactReferences {
    private final VideoMapper videos;
    private final JdbcClient jdbc;

    VideoArtifactReferences(VideoMapper videos, JdbcClient jdbc) {
        this.videos = videos;
        this.jdbc = jdbc;
    }

    public Optional<String> sourceKey(long videoId, long uploadId) {
        var selected =
                videos.selectOne(
                        new QueryWrapper<VideoRow>()
                                .select("source_object_key")
                                .eq("id", videoId)
                                .eq("source_upload_id", uploadId)
                                .isNull("deleted_at")
                                .isNotNull("source_object_key"));
        return Optional.ofNullable(selected).map(VideoRow::sourceObjectKey);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean bindOriginal(long videoId, long uploadId, String objectKey) {
        return jdbc.sql(
                                """
                UPDATE videos SET source_upload_id = ?, source_object_key = ?
                WHERE id = ? AND deleted_at IS NULL AND source_upload_id IS NULL
                """)
                        .params(uploadId, objectKey, videoId)
                        .update()
                == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishHls(long videoId, long uploadId, String prefix, boolean hasCover) {
        int changed =
                jdbc.sql(
                                """
                UPDATE videos SET hls_prefix = ?, generated_cover_ready = ?
                WHERE id = ? AND source_upload_id = ? AND deleted_at IS NULL
                """)
                        .params(prefix, hasCover, videoId, uploadId)
                        .update();
        if (changed != 1) {
            throw new IllegalStateException("Media source changed before commit");
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publishSubtitles(long videoId, long trackId) {
        subtitles(videoId, trackId, "READY");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void markNoSpeech(long videoId) {
        subtitles(videoId, null, "NO_SPEECH");
    }

    private void subtitles(long videoId, Long trackId, String state) {
        videos.update(
                new UpdateWrapper<VideoRow>()
                        .eq("id", videoId)
                        .set("current_subtitle_track_id", trackId)
                        .set("subtitle_state", state));
    }

    public List<CoverCandidate> missingCovers(long afterId) {
        return videos
                .selectList(
                        new QueryWrapper<VideoRow>()
                                .select("id", "hls_prefix")
                                .gt("id", afterId)
                                .isNull("deleted_at")
                                .isNotNull("hls_prefix")
                                .eq("generated_cover_ready", false)
                                .orderByAsc("id")
                                .last("LIMIT 5"))
                .stream()
                .map(video -> new CoverCandidate(video.id(), video.hlsPrefix()))
                .toList();
    }

    public void markCovered(CoverCandidate video) {
        videos.update(
                new UpdateWrapper<VideoRow>()
                        .eq("id", video.id())
                        .eq("hls_prefix", video.prefix())
                        .isNull("deleted_at")
                        .eq("generated_cover_ready", false)
                        .set("generated_cover_ready", true)
                        .setSql("updated_at = updated_at"));
    }

    public record CoverCandidate(long id, String prefix) {}
}
