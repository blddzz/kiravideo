CREATE TABLE users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    username VARCHAR(32) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_users_username UNIQUE (username)
);

CREATE TABLE videos (
    id BIGINT NOT NULL AUTO_INCREMENT,
    author_id BIGINT NOT NULL,
    title VARCHAR(120) NOT NULL,
    description VARCHAR(4000) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'DRAFT',
    deleted_at DATETIME(6) NULL,
    source_upload_id BIGINT NULL,
    source_object_key VARCHAR(512) NULL,
    hls_prefix VARCHAR(512) NULL,
    current_subtitle_track_id BIGINT NULL,
    subtitle_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT fk_videos_author FOREIGN KEY (author_id) REFERENCES users (id),
    INDEX ix_videos_catalog (status, deleted_at, id),
    INDEX ix_videos_author (author_id, deleted_at, id)
);
