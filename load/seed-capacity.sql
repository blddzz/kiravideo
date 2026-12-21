CREATE TABLE perf_seed_digits (n INT PRIMARY KEY);
INSERT INTO perf_seed_digits VALUES (0),(1),(2),(3),(4),(5),(6),(7),(8),(9);
INSERT INTO users (id, username, password_hash) VALUES (1, 'perf_fixture', 'disabled-password')
ON DUPLICATE KEY UPDATE id = id;
INSERT INTO videos (id, author_id, title, description, status, source_upload_id, source_object_key, hls_prefix, subtitle_state)
SELECT n, 1, CONCAT('fixture video ', n), REPEAT('Video performance fixture. ', 20),
       'PUBLISHED', n, CONCAT('fixture/', n), CONCAT('hls/fixture/', n), 'READY'
FROM (
  SELECT 1 + a.n + b.n * 10 + c.n * 100 + d.n * 1000 AS n
  FROM perf_seed_digits a CROSS JOIN perf_seed_digits b CROSS JOIN perf_seed_digits c CROSS JOIN perf_seed_digits d
) numbers;
INSERT INTO videos (id, author_id, title, description, status)
SELECT id + 10000, 1, CONCAT('draft fixture ', id), 'private', 'DRAFT'
FROM videos WHERE id <= 1000;
INSERT INTO processing_tasks (id, video_id, task_type, input_version, execution_status, delivery_status)
SELECT id, id, 'TRANSCRIBE', id, 'SUCCEEDED', 'DELIVERED' FROM videos WHERE id <= 10000;
INSERT INTO video_subtitle_tracks (id, video_id, source_task_id, index_version)
SELECT id, id, id, CONCAT('fixture-', id) FROM videos WHERE id <= 10000;
UPDATE videos SET current_subtitle_track_id = id WHERE id <= 10000;
INSERT INTO video_ai_summary (track_id, summary_text, chapters_json)
SELECT id, 'Fixture summary', JSON_ARRAY() FROM videos WHERE id <= 10000 AND MOD(id, 2) = 0;
ANALYZE TABLE videos, processing_tasks, video_subtitle_tracks, video_ai_summary;
DROP TABLE perf_seed_digits;
