ALTER TABLE videos
    ADD COLUMN generated_cover_ready BOOLEAN NOT NULL DEFAULT FALSE,
    ADD INDEX ix_videos_missing_cover (generated_cover_ready, deleted_at, id);

CREATE TABLE video_custom_covers (
    video_id BIGINT NOT NULL,
    jpeg MEDIUMBLOB NOT NULL,
    PRIMARY KEY (video_id),
    CONSTRAINT fk_custom_cover_video FOREIGN KEY (video_id) REFERENCES videos (id)
);
