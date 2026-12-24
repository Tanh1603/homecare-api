#!/usr/bin/env bash
set -euo pipefail

# Roll back homecare-api image tags to the previous release manifest.
# IMPORTANT: Never auto-downgrades Neon PostgreSQL Flyway schemas.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
RELEASE_DIR="${DEPLOY_DIR}/releases"
PREV_MANIFEST="${RELEASE_DIR}/previous.env"
CONFIRM_SCHEMA_COMPAT="${CONFIRM_SCHEMA_COMPAT:-false}"

read_env_value() {
  local file="$1"
  local key="$2"
  local line raw_val result=""
  while IFS= read -r line || [[ -n "${line}" ]]; do
    line="${line%$'\r'}"
    [[ -z "${line}" || "${line}" =~ ^[[:space:]]*# ]] && continue
    if [[ "${line}" == "${key}="* ]]; then
      raw_val="${line#*=}"
      if [[ "${raw_val}" == \"*\" && "${raw_val}" == *\" && ${#raw_val} -ge 2 ]]; then
        raw_val="${raw_val:1:${#raw_val}-2}"
      elif [[ "${raw_val}" == \'*\' && "${raw_val}" == *\' && ${#raw_val} -ge 2 ]]; then
        raw_val="${raw_val:1:${#raw_val}-2}"
      fi
      result="${raw_val}"
    fi
  done < "${file}"
  printf '%s' "${result}"
}

if [[ ! -f "${PREV_MANIFEST}" ]]; then
  echo "[ERROR] No previous release manifest found at ${PREV_MANIFEST}. Cannot rollback." >&2
  exit 1
fi

if [[ "${CONFIRM_SCHEMA_COMPAT}" != "true" ]]; then
  echo "[ERROR] Refusing automatic rollback without schema compatibility confirmation." >&2
  echo "        Verify Flyway migrations in Neon are backward-compatible, then re-run with CONFIRM_SCHEMA_COMPAT=true." >&2
  exit 2
fi

BACKEND_IMAGE_TAG="$(read_env_value "${PREV_MANIFEST}" "BACKEND_IMAGE_TAG")"

if [[ -z "${BACKEND_IMAGE_TAG}" ]]; then
  echo "[ERROR] Previous manifest ${PREV_MANIFEST} is missing BACKEND_IMAGE_TAG." >&2
  exit 1
fi

echo "[WARN] Rolling back homecare-api images ONLY (DB schemas NOT downgraded): BACKEND_IMAGE_TAG=${BACKEND_IMAGE_TAG}"
HOMECARE_API_DIR="${DEPLOY_DIR}" HOMECARE_API_ENV_FILE="${ENV_FILE}" \
  bash "${DEPLOY_DIR}/deploy.sh" "${BACKEND_IMAGE_TAG}"
