ALTER TABLE media_files
    ADD COLUMN IF NOT EXISTS duration_seconds      DOUBLE PRECISION,
    ADD COLUMN IF NOT EXISTS video_codec           VARCHAR(60),
    ADD COLUMN IF NOT EXISTS audio_codec           VARCHAR(60),
    ADD COLUMN IF NOT EXISTS bitrate_kbps          INT,
    ADD COLUMN IF NOT EXISTS transcoded_s3_key     VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS transcoded_cdn_url    VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS hls_manifest_s3_key   VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS hls_manifest_cdn_url  VARCHAR(1024),
    ADD COLUMN IF NOT EXISTS processing_status     VARCHAR(30) NOT NULL DEFAULT 'COMPLETED',
    ADD COLUMN IF NOT EXISTS processing_error      VARCHAR(500);

CREATE TABLE IF NOT EXISTS media_processing_jobs (
    id              BIGSERIAL PRIMARY KEY,
    media_file_id   BIGINT       NOT NULL REFERENCES media_files(id) ON DELETE CASCADE,
    community_id    BIGINT       NOT NULL,
    target_format   VARCHAR(30)  NOT NULL,
    status          VARCHAR(30)  NOT NULL DEFAULT 'QUEUED',
    output_s3_key   VARCHAR(1024),
    output_cdn_url  VARCHAR(1024),
    error_message   VARCHAR(500),
    started_at      TIMESTAMPTZ,
    completed_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_media_processing_file ON media_processing_jobs (media_file_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_media_processing_status ON media_processing_jobs (status);
