CREATE TABLE video_bloom_control (
    id TINYINT NOT NULL PRIMARY KEY,
    namespace CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
);

INSERT INTO video_bloom_control (id, namespace) VALUES (1, UUID());
