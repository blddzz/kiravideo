package io.github.kiravideo.ai;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.task.TaskExecution;
import io.github.kiravideo.video.VideoArtifactReferences;

import org.apache.ibatis.annotations.Mapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.Collection;
import java.util.List;

@Repository
class SubtitleRepository {
    private static final TypeReference<List<AiSummary.Chapter>> CHAPTERS = new TypeReference<>() {};

    private final TrackMapper tracks;
    private final SegmentMapper segments;
    private final SummaryMapper summaries;
    private final SubtitleBatchWriter batchWriter;
    private final VideoArtifactReferences references;
    private final JsonMapper json;
    private final PrimaryReads reads;

    SubtitleRepository(
            TrackMapper tracks,
            SegmentMapper segments,
            SummaryMapper summaries,
            SubtitleBatchWriter batchWriter,
            VideoArtifactReferences references,
            JsonMapper json,
            PrimaryReads reads) {
        this.tracks = tracks;
        this.segments = segments;
        this.summaries = summaries;
        this.batchWriter = batchWriter;
        this.references = references;
        this.json = json;
        this.reads = reads;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    long saveTranscription(TaskExecution execution, List<RawSegment> transcript) {
        TrackRow track = new TrackRow();
        track.videoId = execution.videoId();
        track.sourceTaskId = execution.taskId();
        tracks.insert(track);

        batchWriter.insert(track.id, transcript);
        references.publishSubtitles(execution.videoId(), track.id);
        return track.id;
    }

    void markNoSpeech(long videoId) {
        references.markNoSpeech(videoId);
    }

    List<SubtitleSegment> segments(long trackId) {
        return mapSegments(
                new QueryWrapper<SegmentRow>().eq("track_id", trackId).orderByAsc("segment_order"));
    }

    List<SubtitleSegment> segments(long trackId, Collection<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return mapSegments(new QueryWrapper<SegmentRow>().eq("track_id", trackId).in("id", ids));
    }

    AiSummary summary(long trackId) {
        SummaryRow row = reads.read("ai-metadata", () -> summaries.selectById(trackId));
        return row == null
                ? null
                : new AiSummary(row.summaryText, json.readValue(row.chaptersJson, CHAPTERS));
    }

    void saveSummary(long trackId, AiSummary summary) {
        SummaryRow row = new SummaryRow();
        row.trackId = trackId;
        row.summaryText = summary.summary();
        row.chaptersJson = json.writeValueAsString(summary.chapters());
        summaries.insert(row);
    }

    String indexVersion(long trackId) {
        TrackRow track = reads.read("ai-metadata", () -> tracks.selectById(trackId));
        return track == null ? null : track.indexVersion;
    }

    void activateIndex(long trackId, String version) {
        tracks.update(
                new UpdateWrapper<TrackRow>().eq("id", trackId).set("index_version", version));
    }

    private List<SubtitleSegment> mapSegments(QueryWrapper<SegmentRow> query) {
        return reads.read("ai-metadata", () -> segments.selectList(query)).stream()
                .map(row -> new SubtitleSegment(row.id, row.subtitleText, row.startMs, row.endMs))
                .toList();
    }

    record RawSegment(String text, long startMs, long endMs) {}

    @TableName("video_subtitle_tracks")
    static class TrackRow {
        @TableId(type = IdType.AUTO)
        Long id;

        Long videoId;
        Long sourceTaskId;
        String indexVersion;
    }

    @TableName("video_subtitle_segments")
    static class SegmentRow {
        @TableId(type = IdType.AUTO)
        Long id;

        Long trackId;
        Integer segmentOrder;
        String subtitleText;
        Long startMs;
        Long endMs;
    }

    @TableName("video_ai_summary")
    static class SummaryRow {
        @TableId(type = IdType.INPUT)
        Long trackId;

        String summaryText;
        String chaptersJson;
    }

    @Mapper
    interface TrackMapper extends BaseMapper<TrackRow> {}

    @Mapper
    interface SegmentMapper extends BaseMapper<SegmentRow> {}

    @Mapper
    interface SummaryMapper extends BaseMapper<SummaryRow> {}
}
