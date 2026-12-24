#!/usr/bin/env bash
set -euo pipefail

# Independent deployment script for homecare-api on Azure VM (/opt/homecare/api).
# Never prints secrets and never runs `docker compose down -v`.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
RELEASE_DIR="${DEPLOY_DIR}/releases"
COMPOSE_FILE="${DEPLOY_DIR}/compose.azure.yml"

NEW_BACKEND_TAG="${1:-}"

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

set -a
# shellcheck disable=SC1090
source "${ENV_FILE}"
set +a

BACKEND_IMAGE_TAG="${NEW_BACKEND_TAG:-${BACKEND_IMAGE_TAG:-}}"
if [[ -z "${BACKEND_IMAGE_TAG}" || "${BACKEND_IMAGE_TAG}" == "latest" ]]; then
  echo "[ERROR] BACKEND_IMAGE_TAG must be a pinned commit SHA/version (never 'latest')." >&2
  exit 1
fi
export BACKEND_IMAGE_TAG

if [[ -f "${RELEASE_DIR}/current.env" ]]; then
  cp "${RELEASE_DIR}/current.env" "${RELEASE_DIR}/previous.env"
fi

# Ensure shared external Docker network exists
docker network inspect homecare-network >/dev/null 2>&1 || docker network create homecare-network

if [[ -n "${GHCR_READ_TOKEN:-}" && -n "${GHCR_USERNAME:-}" ]]; then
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

cat > "${RELEASE_DIR}/current.env" <<EOF
BACKEND_IMAGE_TAG=${BACKEND_IMAGE_TAG}
DEPLOYED_AT=$(date -u +%Y-%m-%dT%H:%M:%SZ)
EOF
chmod 600 "${RELEASE_DIR}/current.env"

echo "[INFO] Running homecare-api healthcheck..."
bash "${DEPLOY_DIR}/healthcheck.sh"

echo "[OK] homecare-api deployment succeeded (tag=${BACKEND_IMAGE_TAG})."
