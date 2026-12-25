package io.github.kiravideo.ai;

import io.github.kiravideo.video.VideoAiReadiness;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@Profile("!worker")
class AiReadiness implements VideoAiReadiness {

    private final AiRepository repository;
    private final SubtitleModels models;

    AiReadiness(AiRepository repository, SubtitleModels models) {
        this.repository = repository;
        this.models = models;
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
                                                track.version() != null && questionsAvailable())));
    }

    @Override
    public boolean questionsAvailable() {
        return models.chatAvailable() && models.embeddingAvailable();
    }

    @Override
    public boolean summaryAvailable() {
        return models.chatAvailable();
    }
}
