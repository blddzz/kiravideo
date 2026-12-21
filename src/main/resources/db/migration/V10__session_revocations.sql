CREATE TABLE session_revocations (
    session_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    expires_at DATETIME(6) NOT NULL,
    INDEX ix_session_revocations_expiry (expires_at)
);
