#!/usr/bin/env bash
set -euo pipefail

# Read-only health check for homecare-api containers (10 containers) + public HTTPS endpoint.
# Independent of homecare-ai-agent (will NOT fail if ai-api is temporarily offline).
# Never sources application .env as Bash.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
COMPOSE_FILE="${DEPLOY_DIR}/compose.azure.yml"
WAIT_SECONDS="${HEALTHCHECK_WAIT_SECONDS:-120}"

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

HOMECARE_DOMAIN=""
MANAGEMENT_PORT="9091"
if [[ -f "${ENV_FILE}" ]]; then
  HOMECARE_DOMAIN="$(read_env_value "${ENV_FILE}" "HOMECARE_DOMAIN")"
  env_mgmt_port="$(read_env_value "${ENV_FILE}" "MANAGEMENT_SERVER_PORT")"
  if [[ -n "${env_mgmt_port}" ]]; then
    MANAGEMENT_PORT="${env_mgmt_port}"
  fi
fi

CONTAINERS=(
  discovery-service
  household-service
  provider-service
  booking-service
  commerce-service
  review-service
  notification-service
  media-service
  api-gateway
  caddy
)

deadline=$((SECONDS + WAIT_SECONDS))
while true; do
  unhealthy=()
  for c in "${CONTAINERS[@]}"; do
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "${c}" 2>/dev/null || echo "missing")"
    if [[ "${status}" != "healthy" && "${status}" != "running" ]]; then
      unhealthy+=("${c}:${status}")
    fi
  done

  if [[ ${#unhealthy[@]} -eq 0 ]]; then
    echo "[OK] All ${#CONTAINERS[@]} homecare-api containers are healthy."
    break
  fi

  if (( SECONDS >= deadline )); then
    echo "[ERROR] Healthcheck timed out after ${WAIT_SECONDS}s. Unhealthy: ${unhealthy[*]}" >&2
    docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" ps >&2 || true
    exit 1
  fi
  sleep 5
done

docker exec api-gateway curl -fsS "http://127.0.0.1:${MANAGEMENT_PORT}/actuator/health" >/dev/null
echo "[OK] API Gateway /actuator/health is UP (port ${MANAGEMENT_PORT})."

if [[ -n "${HOMECARE_DOMAIN}" ]]; then
  curl -fsS --max-time 10 "https://${HOMECARE_DOMAIN}/healthz" | grep -qx "ok"
  echo "[OK] Public HTTPS https://${HOMECARE_DOMAIN}/healthz returned 200 ok."

  actuator_code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "https://${HOMECARE_DOMAIN}/actuator/health" || echo "000")"
  if [[ "${actuator_code}" != "403" ]]; then
    echo "[ERROR] Expected 403 on public /actuator/health, got HTTP ${actuator_code}" >&2
    exit 1
  fi
  echo "[OK] Public /actuator/health is properly blocked (HTTP 403)."
fi
