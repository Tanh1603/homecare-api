#!/usr/bin/env bash
set -euo pipefail

# Independent deployment script for homecare-api on Azure VM (/opt/homecare/api).
# Never sources application .env as Bash, never prints secrets, and never runs `docker compose down -v`.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
RELEASE_DIR="${DEPLOY_DIR}/releases"
COMPOSE_FILE="${DEPLOY_DIR}/compose.azure.yml"

NEW_BACKEND_TAG="${1:-}"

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

validate_image_tag() {
  local tag="$1"
  if [[ -z "${tag}" || "${tag}" == "latest" ]]; then
    echo "[ERROR] BACKEND_IMAGE_TAG must be an immutable pinned SHA or semver tag (never 'latest')." >&2
    return 1
  fi
  if [[ ! "${tag}" =~ ^(sha-[0-9a-f]{7,40}|[0-9a-f]{7,40}|v?[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z._-]+)?)$ ]]; then
    echo "[ERROR] Invalid immutable BACKEND_IMAGE_TAG format: '${tag}'" >&2
    return 1
  fi
}

if [[ ! -f "${ENV_FILE}" ]]; then
  echo "[ERROR] Missing env file: ${ENV_FILE}" >&2
  exit 1
fi
if [[ ! -f "${COMPOSE_FILE}" ]]; then
  echo "[ERROR] Missing compose file: ${COMPOSE_FILE}" >&2
  exit 1
fi

chmod 600 "${ENV_FILE}"
mkdir -p "${RELEASE_DIR}"

ENV_BACKEND_TAG="$(read_env_value "${ENV_FILE}" "BACKEND_IMAGE_TAG")"
GHCR_USERNAME="$(read_env_value "${ENV_FILE}" "GHCR_USERNAME")"
GHCR_READ_TOKEN="$(read_env_value "${ENV_FILE}" "GHCR_READ_TOKEN")"

BACKEND_IMAGE_TAG="${NEW_BACKEND_TAG:-${ENV_BACKEND_TAG}}"
validate_image_tag "${BACKEND_IMAGE_TAG}"
export BACKEND_IMAGE_TAG

if [[ -f "${RELEASE_DIR}/current.env" ]]; then
  CURRENT_TAG="$(read_env_value "${RELEASE_DIR}/current.env" "BACKEND_IMAGE_TAG")"
  if [[ -n "${CURRENT_TAG}" && "${CURRENT_TAG}" != "${BACKEND_IMAGE_TAG}" ]]; then
    cp "${RELEASE_DIR}/current.env" "${RELEASE_DIR}/previous.env"
    chmod 600 "${RELEASE_DIR}/previous.env"
  fi
fi

# Ensure shared external Docker network exists
docker network inspect homecare-network >/dev/null 2>&1 || docker network create homecare-network

if [[ -n "${GHCR_READ_TOKEN}" && -n "${GHCR_USERNAME}" ]]; then
  echo "[INFO] Logging into ghcr.io as ${GHCR_USERNAME}..."
  printf '%s' "${GHCR_READ_TOKEN}" | docker login ghcr.io -u "${GHCR_USERNAME}" --password-stdin >/dev/null
fi

echo "[INFO] Validating homecare-api Docker Compose config..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" config -q

echo "[INFO] Pulling backend images (tag=${BACKEND_IMAGE_TAG})..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" pull

echo "[INFO] Starting discovery-service..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d discovery-service

echo "[INFO] Starting 7 Java microservices, gateway, and caddy..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d \
  household-service provider-service booking-service commerce-service \
  review-service notification-service media-service gateway caddy

echo "[INFO] Running homecare-api healthcheck..."
HOMECARE_API_DIR="${DEPLOY_DIR}" HOMECARE_API_ENV_FILE="${ENV_FILE}" \
  bash "${DEPLOY_DIR}/healthcheck.sh"

cat > "${RELEASE_DIR}/current.env" <<EOF
BACKEND_IMAGE_TAG=${BACKEND_IMAGE_TAG}
DEPLOYED_AT=$(date -u +%Y-%m-%dT%H:%M:%SZ)
EOF
chmod 600 "${RELEASE_DIR}/current.env"

echo "[OK] homecare-api deployment succeeded (tag=${BACKEND_IMAGE_TAG})."
