-- Cover the public hint projection without copying title/description into the index.
CREATE INDEX ix_videos_catalog_hint ON videos
    (status, deleted_at, id DESC, updated_at, current_subtitle_track_id, subtitle_state);
CREATE INDEX ix_videos_captions_hint ON videos
    (status, deleted_at, subtitle_state, id DESC, updated_at, current_subtitle_track_id);
