-- V3__record_uploader.sql
-- Who uploaded the file. Null for files stored before this was recorded.

ALTER TABLE media_files
    ADD COLUMN IF NOT EXISTS uploaded_by BIGINT;

CREATE INDEX IF NOT EXISTS idx_media_uploaded_by ON media_files (community_id, uploaded_by);
