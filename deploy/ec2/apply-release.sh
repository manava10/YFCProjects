#!/usr/bin/env bash
# ==============================================================================
# YFC Transport ERP — Atomic EC2 Release Script (invoked via AWS SSM)
#
# Usage:
#   sudo bash apply-release.sh <s3-bucket> <release-tag>
#
# IMPORTANT — Database migration safety:
#   Flyway migrations are forward-only. Before deploying a release that includes
#   new SQL migrations, take a manual RDS snapshot first. If the backend fails
#   its health check, this script automatically rolls back /opt/yfc/current.jar,
#   but it cannot revert database schema changes already applied by Flyway.
#
# What this script does:
#   1. Downloads yfc-backend.jar and frontend-dist.tar.gz from S3 into a temp dir.
#   2. Atomically activates the new backend JAR via /opt/yfc/current.jar symlink
#      and restarts yfc-backend.service.
#   3. Waits up to 90s for http://127.0.0.1:8080/actuator/health to report UP.
#      - If unhealthy: prints recent journalctl logs, automatically rolls back
#        to the previous JAR (if one existed) without touching the live frontend,
#        and exits non-zero.
#   4. Once backend is verified UP, stages frontend/dist into a versioned folder
#      under /var/www/yfc-releases/frontend-<release-tag>/ and atomically swaps
#      the /var/www/yfc symlink (enabling instant manual frontend rollback too).
#   5. Prunes old backend JARs and frontend release dirs, retaining the newest 5.
# ==============================================================================
set -euo pipefail

export PATH="/snap/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

if [ "$#" -ne 2 ]; then
  echo "Usage: $0 <s3-bucket> <release-tag>" >&2
  exit 1
fi

BUCKET="$1"
RELEASE_TAG="$2"

# Guard against unexpected characters in release tag / bucket name
if [[ ! "$BUCKET" =~ ^[a-z0-9.-]+$ ]]; then
  echo "Invalid S3 bucket name: $BUCKET" >&2
  exit 1
fi
if [[ ! "$RELEASE_TAG" =~ ^[a-zA-Z0-9._-]+$ ]]; then
  echo "Invalid release tag: $RELEASE_TAG" >&2
  exit 1
fi

if ! command -v aws >/dev/null 2>&1; then
  echo "ERROR: AWS CLI ('aws') is not installed on EC2. Install it with: sudo snap install aws-cli --classic" >&2
  exit 1
fi

WORK_DIR="$(mktemp -d "/tmp/yfc-deploy-${RELEASE_TAG}.XXXXXX")"
cleanup() {
  rm -rf "$WORK_DIR"
  rm -f "/tmp/apply-release-${RELEASE_TAG}.sh"
}
trap cleanup EXIT

S3_PREFIX="s3://${BUCKET}/deployments/${RELEASE_TAG}"
NEW_JAR="/opt/yfc/releases/yfc-backend-${RELEASE_TAG}.jar"
FRONTEND_RELEASES_DIR="/var/www/yfc-releases"
NEW_FRONTEND_DIR="${FRONTEND_RELEASES_DIR}/frontend-${RELEASE_TAG}"

echo "==> [1/5] Downloading release '${RELEASE_TAG}' from ${S3_PREFIX}..."
aws s3 cp "${S3_PREFIX}/yfc-backend.jar" "${WORK_DIR}/yfc-backend.jar" --only-show-errors
aws s3 cp "${S3_PREFIX}/frontend-dist.tar.gz" "${WORK_DIR}/frontend-dist.tar.gz" --only-show-errors

# Verify both downloads are non-empty before touching the live server
if [ ! -s "${WORK_DIR}/yfc-backend.jar" ] || [ ! -s "${WORK_DIR}/frontend-dist.tar.gz" ]; then
  echo "ERROR: Downloaded artifact is empty." >&2
  exit 1
fi

# Remember the previously active JAR so we can auto-rollback if health check fails
PREV_JAR=""
if [ -L /opt/yfc/current.jar ]; then
  PREV_JAR="$(readlink -f /opt/yfc/current.jar || true)"
fi

echo "==> [2/5] Installing backend JAR to ${NEW_JAR}..."
mkdir -p /opt/yfc/releases
install -o yfc -g yfc -m 500 "${WORK_DIR}/yfc-backend.jar" "${NEW_JAR}"
ln -sfn "${NEW_JAR}" /opt/yfc/current.jar

echo "==> [3/5] Restarting yfc-backend.service..."
systemctl restart yfc-backend

echo "==> [4/5] Waiting for backend health check (http://127.0.0.1:8080/actuator/health)..."
HEALTHY=0
for attempt in $(seq 1 45); do
  if curl -fsS --max-time 3 http://127.0.0.1:8080/actuator/health 2>/dev/null | grep -q '"status":"UP"'; then
    HEALTHY=1
    echo "    Backend reported UP on attempt ${attempt}."
    break
  fi
  sleep 2
done

if [ "$HEALTHY" -ne 1 ]; then
  echo "ERROR: Backend failed to become healthy within 90 seconds!" >&2
  echo "--- Last 80 lines of yfc-backend logs ---" >&2
  journalctl -u yfc-backend -n 80 --no-pager >&2 || true

  if [ -n "$PREV_JAR" ] && [ -f "$PREV_JAR" ] && [ "$PREV_JAR" != "$NEW_JAR" ]; then
    echo "--- Automatically rolling back /opt/yfc/current.jar to ${PREV_JAR} ---" >&2
    ln -sfn "$PREV_JAR" /opt/yfc/current.jar
    systemctl restart yfc-backend || true
    rm -f "${NEW_JAR}"
  fi
  exit 1
fi

echo "==> [5/5] Deploying versioned frontend static bundle to ${NEW_FRONTEND_DIR}..."
mkdir -p "${FRONTEND_RELEASES_DIR}"
rm -rf "${NEW_FRONTEND_DIR}"
mkdir -p "${NEW_FRONTEND_DIR}"
tar -xzf "${WORK_DIR}/frontend-dist.tar.gz" -C "${NEW_FRONTEND_DIR}"

if [ ! -f "${NEW_FRONTEND_DIR}/index.html" ]; then
  echo "ERROR: Extracted frontend archive does not contain index.html!" >&2
  rm -rf "${NEW_FRONTEND_DIR}"
  exit 1
fi

chown -R ubuntu:www-data "${NEW_FRONTEND_DIR}"
chmod -R u=rwX,g=rX,o=rX "${NEW_FRONTEND_DIR}"

# One-time migration if /var/www/yfc was previously a plain directory rather than a symlink
if [ -d /var/www/yfc ] && [ ! -L /var/www/yfc ]; then
  mv /var/www/yfc "${FRONTEND_RELEASES_DIR}/frontend-pre-symlink-${RELEASE_TAG}"
fi

# Atomically swap the /var/www/yfc symlink so Nginx never sees a partial directory state
NEXT_LINK="/var/www/.yfc-next-${RELEASE_TAG}"
ln -sfn "${NEW_FRONTEND_DIR}" "${NEXT_LINK}"
mv -Tf "${NEXT_LINK}" /var/www/yfc

# Retain the 5 most recent backend JARs and frontend releases for quick manual rollback
ls -1t /opt/yfc/releases/yfc-backend-*.jar 2>/dev/null | tail -n +6 | xargs -r rm -f
ls -1dt "${FRONTEND_RELEASES_DIR}"/frontend-* 2>/dev/null | tail -n +6 | xargs -r rm -rf

echo "==> Deployment '${RELEASE_TAG}' succeeded! Backend UP and frontend symlink updated."
