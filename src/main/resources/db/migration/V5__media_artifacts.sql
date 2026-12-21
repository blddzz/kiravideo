CREATE TABLE media_artifacts (
    task_id BIGINT NOT NULL,
    execution_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    object_prefix VARCHAR(180) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (task_id, execution_id),
    UNIQUE KEY uq_media_object_prefix (object_prefix),
    INDEX ix_media_artifact_age (created_at),
    CONSTRAINT fk_media_task FOREIGN KEY (task_id) REFERENCES processing_tasks (id),
    CONSTRAINT fk_media_video FOREIGN KEY (video_id) REFERENCES videos (id)
);
