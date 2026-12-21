CREATE TABLE video_subtitle_tracks (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    video_id BIGINT NOT NULL,
    source_task_id BIGINT NOT NULL,
    index_version VARCHAR(64),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_subtitle_tracks_video FOREIGN KEY (video_id) REFERENCES videos(id),
    CONSTRAINT fk_subtitle_tracks_task FOREIGN KEY (source_task_id) REFERENCES processing_tasks(id),
    CONSTRAINT uk_subtitle_tracks_task UNIQUE (source_task_id)
);

CREATE TABLE video_subtitle_segments (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    track_id BIGINT NOT NULL,
    segment_order INT NOT NULL,
    subtitle_text TEXT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    CONSTRAINT fk_subtitle_segments_track FOREIGN KEY (track_id) REFERENCES video_subtitle_tracks(id),
    CONSTRAINT uk_subtitle_segment_order UNIQUE (track_id, segment_order),
    CONSTRAINT ck_subtitle_time_range CHECK (start_ms >= 0 AND end_ms > start_ms)
);

CREATE TABLE video_ai_summary (
    track_id BIGINT NOT NULL PRIMARY KEY,
    summary_text TEXT NOT NULL,
    chapters_json JSON NOT NULL,
    CONSTRAINT fk_video_ai_summary_track FOREIGN KEY (track_id) REFERENCES video_subtitle_tracks(id)
);

CREATE TABLE video_question_quota (
    user_id BIGINT NOT NULL PRIMARY KEY,
    window_hour BIGINT NOT NULL,
    used_count INT NOT NULL,
    CONSTRAINT fk_video_question_quota_user FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE video_subtitle_index_attempts (
    version VARCHAR(64) NOT NULL PRIMARY KEY,
    video_id BIGINT NOT NULL,
    track_id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    execution_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_subtitle_index_attempts_created (created_at),
    CONSTRAINT fk_subtitle_index_attempt_video FOREIGN KEY (video_id) REFERENCES videos(id),
    CONSTRAINT fk_subtitle_index_attempt_track FOREIGN KEY (track_id) REFERENCES video_subtitle_tracks(id),
    CONSTRAINT fk_subtitle_index_attempt_task FOREIGN KEY (task_id) REFERENCES processing_tasks(id)
);
