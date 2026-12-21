-- Keep the current HLS prefix readable until the new execution commits its complete replacement.
UPDATE processing_tasks t
JOIN videos v ON v.id = t.video_id AND v.source_upload_id = t.input_version
SET t.execution_status = 'PENDING', t.execution_attempts = 0, t.worker_id = NULL,
    t.lease_until = NULL, t.retry_at = NULL, t.error_code = NULL, t.result_ref = NULL,
    t.delivery_status = 'PENDING', t.delivery_round = t.delivery_round + 1,
    t.delivery_token = NULL, t.delivery_available_at = CURRENT_TIMESTAMP(6)
WHERE t.task_type = 'TRANSCODE' AND t.execution_status = 'SUCCEEDED'
    AND v.deleted_at IS NULL AND v.hls_prefix IS NOT NULL;
