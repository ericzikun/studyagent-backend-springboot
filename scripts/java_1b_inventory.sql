-- Read only. Run against the target schema before switching to shared storage.
-- Candidate counts only. Confirm actual use and object readability separately.
SELECT DATABASE() AS target_db;

SELECT COUNT(*) AS legacy_files_without_key
FROM files
WHERE NULLIF(TRIM(oss_key), '') IS NULL;

SELECT COUNT(*) AS attachments_on_disk
FROM verla_attachments
WHERE deleted_at IS NULL AND storage_uri LIKE 'file:%';

SELECT COUNT(*) AS editor_assets_on_disk
FROM verla_editor_assets
WHERE storage_uri LIKE 'file:%';

SELECT COUNT(*) AS notes_with_legacy_audio_urls
FROM demo_note_conversation
WHERE blog_audio_status = 'READY' AND blog_audio_json LIKE '%/v1/demo/note/blog-audio/%';

SELECT COUNT(*) AS task_outputs_to_review
FROM task_outputs
WHERE COALESCE(content_text, '') = '' AND COALESCE(log_text, '') = ''
  AND NULLIF(TRIM(file_path), '') IS NOT NULL;
