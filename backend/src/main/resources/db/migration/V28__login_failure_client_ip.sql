-- Track client IP on failed sign-in attempts so one caller cannot lock out a username for others.
ALTER TABLE login_failures ADD COLUMN client_ip VARCHAR(64) NOT NULL DEFAULT 'unknown';
CREATE INDEX ix_login_failures_user_ip ON login_failures(username, client_ip, failed_at);
