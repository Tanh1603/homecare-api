#!/usr/bin/env bash
set -euo pipefail

# Roll back homecare-api image tags to the previous release manifest.
# IMPORTANT: Never auto-downgrades Neon PostgreSQL Flyway schemas.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
RELEASE_DIR="${DEPLOY_DIR}/releases"
PREV_MANIFEST="${RELEASE_DIR}/previous.env"
CONFIRM_SCHEMA_COMPAT="${CONFIRM_SCHEMA_COMPAT:-false}"

if [[ ! -f "${PREV_MANIFEST}" ]]; then
  echo "[ERROR] No previous release manifest found at ${PREV_MANIFEST}. Cannot rollback." >&2
  exit 1
fi

if [[ "${CONFIRM_SCHEMA_COMPAT}" != "true" ]]; then
  echo "[ERROR] Refusing automatic rollback without schema compatibility confirmation." >&2
  echo "        Verify Flyway migrations in Neon are backward-compatible, then re-run with CONFIRM_SCHEMA_COMPAT=true." >&2
  exit 2
fi

# shellcheck disable=SC1090
source "${PREV_MANIFEST}"

if [[ -z "${BACKEND_IMAGE_TAG:-}" ]]; then
  echo "[ERROR] Previous manifest ${PREV_MANIFEST} is missing BACKEND_IMAGE_TAG." >&2
  exit 1
fi

echo "[WARN] Rolling back homecare-api images ONLY (DB schemas NOT downgraded): BACKEND_IMAGE_TAG=${BACKEND_IMAGE_TAG}"
HOMECARE_API_DIR="${DEPLOY_DIR}" HOMECARE_API_ENV_FILE="${ENV_FILE}" \
  bash "${DEPLOY_DIR}/deploy.sh" "${BACKEND_IMAGE_TAG}"
