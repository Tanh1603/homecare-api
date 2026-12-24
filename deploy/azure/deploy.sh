#!/usr/bin/env bash
set -euo pipefail

# Independent deployment script for homecare-api on Azure VM (/opt/homecare/api).
# - Syncs /opt/homecare/api/.env atomically (chmod 600) from Azure Key Vault via VM Managed Identity
#   when AZURE_KEY_VAULT_NAME and AZURE_KEY_VAULT_SECRET_NAME are set.
# - Validates required configuration before replacing .env or starting containers.
# - Never overwrites a valid .env with empty/invalid content.
# - Never sources application .env as Bash, never prints secrets, and never runs `docker compose down -v`.

DEPLOY_DIR="${HOMECARE_API_DIR:-/opt/homecare/api}"
ENV_FILE="${HOMECARE_API_ENV_FILE:-${DEPLOY_DIR}/.env}"
RELEASE_DIR="${DEPLOY_DIR}/releases"
COMPOSE_FILE="${DEPLOY_DIR}/compose.azure.yml"
AZURE_KEY_VAULT_NAME="${AZURE_KEY_VAULT_NAME:-}"
AZURE_KEY_VAULT_SECRET_NAME="${AZURE_KEY_VAULT_SECRET_NAME:-}"

NEW_BACKEND_TAG="${1:-}"

REQUIRED_ENV_KEYS=(
  HOMECARE_DOMAIN
  GHCR_OWNER
  EUREKA_USERNAME
  EUREKA_PASSWORD
  INTERNAL_GATEWAY_SECRET
  INTERNAL_WORKLOAD_TOKEN
  CORS_ALLOWED_ORIGINS
  REDIS_URL
  RABBITMQ_URL
  HOUSEHOLD_DB_URL
  HOUSEHOLD_DB_USER
  HOUSEHOLD_DB_PASSWORD
  PROVIDER_DB_URL
  PROVIDER_DB_USER
  PROVIDER_DB_PASSWORD
  BOOKING_DB_URL
  BOOKING_DB_USER
  BOOKING_DB_PASSWORD
  COMMERCE_DB_URL
  COMMERCE_DB_USER
  COMMERCE_DB_PASSWORD
  REVIEW_DB_URL
  REVIEW_DB_USER
  REVIEW_DB_PASSWORD
  NOTIFICATION_DB_URL
  NOTIFICATION_DB_USER
  NOTIFICATION_DB_PASSWORD
  MEDIA_DB_URL
  MEDIA_DB_USER
  MEDIA_DB_PASSWORD
  SUPABASE_URL
  SUPABASE_SECRET_KEY
  SUPABASE_JWKS_URI
  SUPABASE_JWT_ISSUER
  VNPAY_TMN_CODE
  VNPAY_HASH_SECRET
  VNPAY_RETURN_URL
)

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

validate_env_file() {
  local file="$1"
  if [[ ! -s "${file}" ]]; then
    echo "[ERROR] Environment file '${file}' is missing or empty." >&2
    return 1
  fi
  local missing=()
  local placeholders=()
  local placeholder_re='replace_with_|<neon-host>|<project-ref>|<aiven-redis-host>|<cloudamqp-host>|your-web-portal\.example\.com'
  local key val
  for key in "${REQUIRED_ENV_KEYS[@]}"; do
    val="$(read_env_value "${file}" "${key}")"
    if [[ -z "${val}" ]]; then
      missing+=("${key}")
    elif [[ "${val}" =~ ${placeholder_re} ]]; then
      placeholders+=("${key}")
    fi
  done
  if (( ${#missing[@]} > 0 )); then
    echo "[ERROR] Missing required keys in '${file}': ${missing[*]}" >&2
    return 1
  fi
  if (( ${#placeholders[@]} > 0 )); then
    echo "[ERROR] Unreplaced template placeholders in '${file}' for keys: ${placeholders[*]}" >&2
    return 1
  fi
}

sync_env_from_keyvault() {
  local kv_name="$1"
  local secret_name="$2"
  if [[ ! "${kv_name}" =~ ^[a-zA-Z][a-zA-Z0-9-]{1,22}[a-zA-Z0-9]$ ]]; then
    echo "[ERROR] Invalid AZURE_KEY_VAULT_NAME: '${kv_name}'" >&2
    return 1
  fi
  if [[ ! "${secret_name}" =~ ^[a-zA-Z0-9-]+$ ]]; then
    echo "[ERROR] Invalid AZURE_KEY_VAULT_SECRET_NAME: '${secret_name}'" >&2
    return 1
  fi

  local imds_url="${AZURE_IMDS_ENDPOINT:-http://169.254.169.254/metadata/identity/oauth2/token?api-version=2018-02-01&resource=https%3A%2F%2Fvault.azure.net}"
  local kv_base="${AZURE_KEY_VAULT_BASE_URL:-https://${kv_name}.vault.azure.net}"

  echo "[INFO] Fetching homecare-api runtime .env from Key Vault '${kv_name}' (secret='${secret_name}') via VM Managed Identity..."
  local access_token
  access_token="$(curl -fsS --max-time 15 -H "Metadata:true" "${imds_url}" | jq -er '.access_token')"

  mkdir -p "${DEPLOY_DIR}"
  local tmp_env=""
  tmp_env="$(umask 077 && mktemp "${DEPLOY_DIR}/.env.tmp.XXXXXX")"
  trap 'if [[ -n "${tmp_env:-}" && -f "${tmp_env}" ]]; then rm -f "${tmp_env}"; fi' RETURN

  curl -fsS --max-time 20 -H "Authorization: Bearer ${access_token}" \
    "${kv_base}/secrets/${secret_name}?api-version=7.4" \
    | jq -er '.value' \
    | tr -d '\r' > "${tmp_env}"

  chmod 600 "${tmp_env}"

  # Never overwrite an existing valid .env with empty or invalid content
  validate_env_file "${tmp_env}"

  mv -f "${tmp_env}" "${ENV_FILE}"
  tmp_env=""
  chmod 600 "${ENV_FILE}"
  echo "[OK] Atomically synced and validated ${ENV_FILE} (chmod 600)."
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

if [[ ! -f "${COMPOSE_FILE}" ]]; then
  echo "[ERROR] Missing compose file: ${COMPOSE_FILE}" >&2
  exit 1
fi

if [[ -n "${AZURE_KEY_VAULT_NAME}" && -n "${AZURE_KEY_VAULT_SECRET_NAME}" ]]; then
  sync_env_from_keyvault "${AZURE_KEY_VAULT_NAME}" "${AZURE_KEY_VAULT_SECRET_NAME}"
fi

validate_env_file "${ENV_FILE}"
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
