CREATE TABLE site_media (
  id UUID PRIMARY KEY,
  filename VARCHAR(160) NOT NULL,
  media_type VARCHAR(30) NOT NULL CHECK (media_type IN ('image/jpeg', 'image/png', 'image/webp')),
  byte_size INTEGER NOT NULL CHECK (byte_size BETWEEN 1 AND 5242880),
  sha256 VARCHAR(64) NOT NULL,
  storage_backend VARCHAR(20) NOT NULL DEFAULT 'DATABASE' CHECK (storage_backend IN ('DATABASE', 'LOCAL', 'S3')),
  storage_key VARCHAR(255),
  content BYTEA,
  uploaded_by VARCHAR(100) NOT NULL,
  uploaded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
