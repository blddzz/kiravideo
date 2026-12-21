package io.github.kiravideo.ai;

import io.github.kiravideo.infra.database.PrimaryReads;
import io.github.kiravideo.task.ProcessingTasks;
import io.github.kiravideo.task.TaskExecutionStatus;
import io.github.kiravideo.task.TaskType;
import io.github.kiravideo.video.VideoAccess;
import io.github.kiravideo.video.VideoAiReadiness;
import io.github.kiravideo.video.VideoRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Profile("!worker")
class VideoAiService implements VideoAiReadiness {

    private static final Logger log = LoggerFactory.getLogger(VideoAiService.class);
    private static final int QUESTION_CONTEXT_CHARS = 20_000;
    private static final int QUESTION_CONTEXT_SEGMENTS = 18;
    private static final Answer INSUFFICIENT =
            new Answer("当前视频中的字幕证据不足，无法回答这个问题。", List.of(), true);

    private final VideoAccess videos;
    private final AiRepository repository;
    private final SubtitleRepository subtitles;
    private final SubtitleModels models;
    private final QdrantSubtitleIndex index;
    private final AiSettings settings;
    private final QuestionRateLimit questionRate;
    private final PrimaryReads reads;
    private final ProcessingTasks tasks;

    VideoAiService(
            VideoAccess videos,
            AiRepository repository,
            SubtitleRepository subtitles,
            SubtitleModels models,
            QdrantSubtitleIndex index,
            AiSettings settings,
            QuestionRateLimit questionRate,
            PrimaryReads reads,
            ProcessingTasks tasks) {
        this.videos = videos;
        this.repository = repository;
        this.subtitles = subtitles;
        this.models = models;
        this.index = index;
        this.settings = settings;
        this.questionRate = questionRate;
        this.reads = reads;
        this.tasks = tasks;
    }

    @Override
    public Status get(long trackId) {
        return getAll(List.of(trackId)).getOrDefault(trackId, new Status(false, false));
    }

    @Override
    public Map<Long, Status> getAll(Collection<Long> trackIds) {
        if (trackIds.isEmpty()) {
            return Map.of();
        }
        return repository.trackReadiness(trackIds).stream()
                .collect(
                        Collectors.toMap(
                                AiRepository.TrackReadiness::id,
                                track ->
                                        new Status(
                                                track.hasSummary(),
                                                questionsReady(track.version()))));
    }

    @Override
    public boolean questionsAvailable() {
        return models.chatAvailable() && models.embeddingAvailable();
    }

    @Override
    public boolean summaryAvailable() {
        return models.chatAvailable();
    }

    Subtitles subtitles(long videoId, Long viewerId) {
        var video = videos.requireVisible(videoId, viewerId);
        Long trackId = video.currentSubtitleTrackId();
        return trackId == null
                ? new Subtitles(subtitleReadiness(video), List.of())
                : new Subtitles(Readiness.READY, subtitles.segments(trackId));
    }

    Summary summary(long videoId, Long viewerId) {
        var video = videos.requireVisible(videoId, viewerId);
        Long trackId = video.currentSubtitleTrackId();
        if (trackId == null) {
            return new Summary(
                    models.chatAvailable() ? subtitleReadiness(video) : Readiness.UNAVAILABLE,
                    null,
                    List.of(),
                    false);
        }
        var summary = subtitles.summary(trackId);
        boolean questionsReady = questionsReady(subtitles.indexVersion(trackId));
        if (summary != null) {
            return new Summary(
                    Readiness.READY, summary.summary(), summary.chapters(), questionsReady);
        }
        var status =
                !models.chatAvailable()
                        ? Readiness.UNAVAILABLE
                        : readinessFromTask(
                                tasks.currentStates(videoId, null, trackId, "ai-metadata")
                                        .get(TaskType.SUMMARIZE));
        return new Summary(status, null, List.of(), questionsReady);
    }

    Answer question(long videoId, long userId, String question) {
        var video = videos.requireVisible(videoId, userId);
        Long trackId = video.currentSubtitleTrackId();
        String version = trackId == null ? null : subtitles.indexVersion(trackId);
        if (version == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "字幕索引尚未就绪");
        }
        if (!questionsReady(version)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "问答服务暂不可用");
        }
        if (!questionRate.allow()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "问答服务繁忙，请稍后重试");
        }
        if (!reads.read(
                "question-quota",
                () -> repository.consumeQuestion(userId, settings.hourlyQuestionLimit()))) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "本小时的提问次数已用完");
        }

        List<SubtitleSegment> offered;
        SubtitleModels.ProposedAnswer proposed;
        try {
            var ids = index.search(videoId, version, question, models.embed(question));
            offered = selectContext(ids, subtitles.segments(trackId, ids));
            proposed = offered.isEmpty() ? null : models.answer(question, offered);
        } catch (RuntimeException failure) {
            log.warn(
                    "Video question provider failed videoId={} cause={}",
                    videoId,
                    failure.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "问答服务暂不可用");
        }

        var current = videos.requireVisible(videoId, userId);
        if (proposed == null
                || !Objects.equals(trackId, current.currentSubtitleTrackId())
                || !version.equals(subtitles.indexVersion(trackId))) {
            return INSUFFICIENT;
        }
        Set<Long> allowed = offered.stream().map(SubtitleSegment::id).collect(Collectors.toSet());
        if (!allowed.containsAll(proposed.segmentIds())) {
            return INSUFFICIENT;
        }
        var original =
                subtitles.segments(trackId, proposed.segmentIds()).stream()
                        .collect(Collectors.toMap(SubtitleSegment::id, Function.identity()));
        if (original.size() != proposed.segmentIds().size()) {
            return INSUFFICIENT;
        }
        return new Answer(
                proposed.answer(),
                proposed.segmentIds().stream().map(original::get).toList(),
                false);
    }

    private static List<SubtitleSegment> selectContext(
            List<Long> rankedIds, List<SubtitleSegment> candidates) {
        var originals =
                candidates.stream()
                        .collect(Collectors.toMap(SubtitleSegment::id, Function.identity()));
        var result = new ArrayList<SubtitleSegment>();
        int chars = 0;
        for (long id : rankedIds) {
            var segment = originals.get(id);
            if (segment != null && chars + segment.text().length() <= QUESTION_CONTEXT_CHARS) {
                result.add(segment);
                chars += segment.text().length();
                if (result.size() == QUESTION_CONTEXT_SEGMENTS) {
                    break;
                }
            }
        }
        return result;
    }

    private Readiness subtitleReadiness(VideoRow video) {
        if (video.sourceUploadId() == null || "NO_SPEECH".equals(video.subtitleState())) {
            return Readiness.UNAVAILABLE;
        }
        return readinessFromTask(
                tasks.currentStates(video.id(), video.sourceUploadId(), null, "ai-metadata")
                        .get(TaskType.TRANSCRIBE));
    }

    private static Readiness readinessFromTask(TaskExecutionStatus status) {
        return status != null && status.isTerminal() ? Readiness.FAILED : Readiness.PENDING;
    }

    private boolean questionsReady(String version) {
        return version != null && models.chatAvailable() && models.embeddingAvailable();
    }

    enum Readiness {
        PENDING,
        READY,
        UNAVAILABLE,
        FAILED
    }

    record Subtitles(Readiness status, List<SubtitleSegment> segments) {}

    record Summary(
            Readiness status,
            String summary,
            List<AiSummary.Chapter> chapters,
            boolean questionsReady) {}

    record Answer(String answer, List<SubtitleSegment> evidence, boolean insufficientEvidence) {}
}
