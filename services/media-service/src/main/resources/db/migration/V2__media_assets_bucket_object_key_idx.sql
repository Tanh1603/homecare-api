CREATE INDEX IF NOT EXISTS idx_media_assets_bucket_object_key
    ON media_assets (bucket, object_key);
