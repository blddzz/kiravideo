package io.github.kiravideo.video;

import java.time.LocalDateTime;

public record VideoView(
        long id,
        long authorId,
        String title,
        String description,
        String status,
        boolean sourceReady,
        boolean hlsReady,
        boolean subtitleReady,
        String subtitleState,
        boolean aiReady,
        boolean questionsReady,
        LocalDateTime createdAt,
        LocalDateTime updatedAt) {}
