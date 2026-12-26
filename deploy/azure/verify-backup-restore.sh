#!/usr/bin/env bash
set -euo pipefail

# S22 — Safe backup & isolated recovery verification for the 7 HomeCare PostgreSQL databases.
# - Backup-only mode (default): pg_dump custom format + SHA-256 manifest + pg_restore --list TOC check.
# - Isolated restore drill (opt-in HOMECARE_ISOLATED_RESTORE_DRILL=true): spawns a disposable local
#   postgres:17-alpine container (--network none, no published ports, generated DB name), restores
#   inside that container only, verifies restored objects, and always removes the container on EXIT.
# - NEVER allows arbitrary external restore destinations (HOMECARE_VERIFY_RESTORE_DB_URL is rejected).
# - NEVER sources .env as Bash and NEVER prints database credentials.

ENV_FILE="${HOMECARE_API_ENV_FILE:-/opt/homecare/api/.env}"
BACKUP_ROOT="${HOMECARE_BACKUP_DIR:-/opt/homecare/backups}"
ISOLATED_RESTORE_DRILL="${HOMECARE_ISOLATED_RESTORE_DRILL:-false}"
DRILL_PG_IMAGE="${HOMECARE_DRILL_PG_IMAGE:-postgres:17-alpine}"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
RUN_ID="${TIMESTAMP}-$$"
OUT_DIR="${BACKUP_ROOT}/${TIMESTAMP}"
CREATED_DRILL_CONTAINER=""

# Fail closed BEFORE any work if an arbitrary external restore destination is supplied
if [[ -n "${HOMECARE_VERIFY_RESTORE_DB_URL:-}" ]]; then
  echo "[ERROR] Refused: arbitrary external restore destination (HOMECARE_VERIFY_RESTORE_DB_URL) is forbidden." >&2
  echo "        Use HOMECARE_ISOLATED_RESTORE_DRILL=true to run an isolated disposable container restore drill." >&2
  exit 2
fi

if [[ "${ISOLATED_RESTORE_DRILL}" != "true" && "${ISOLATED_RESTORE_DRILL}" != "false" ]]; then
  echo "[ERROR] Invalid HOMECARE_ISOLATED_RESTORE_DRILL='${ISOLATED_RESTORE_DRILL}' (expected 'true' or 'false')." >&2
  exit 2
fi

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

jdbc_to_libpq() {
  local jdbc="$1"
  printf '%s' "${jdbc#jdbc:}"
}

if [[ ! -f "${ENV_FILE}" ]]; then
  echo "[ERROR] Missing env file: ${ENV_FILE}" >&2
  exit 1
fi

for bin in pg_dump pg_restore sha256sum; do
  if ! command -v "${bin}" >/dev/null 2>&1; then
    echo "[ERROR] Required binary '${bin}' not found in PATH." >&2
    exit 1
  fi
done

if [[ "${ISOLATED_RESTORE_DRILL}" == "true" ]] && ! command -v docker >/dev/null 2>&1; then
  echo "[ERROR] Isolated restore drill requires 'docker' in PATH." >&2
  exit 1
fi

umask 077
mkdir -p "${OUT_DIR}"

SERVICES=(HOUSEHOLD PROVIDER BOOKING COMMERCE REVIEW NOTIFICATION MEDIA)
manifest_entries=()

for svc in "${SERVICES[@]}"; do
  db_lower="$(printf '%s' "${svc}" | tr '[:upper:]' '[:lower:]')_db"
  jdbc_url="$(read_env_value "${ENV_FILE}" "${svc}_DB_URL")"
  db_user="$(read_env_value "${ENV_FILE}" "${svc}_DB_USER")"
  db_pass="$(read_env_value "${ENV_FILE}" "${svc}_DB_PASSWORD")"
  if [[ -z "${jdbc_url}" || -z "${db_user}" || -z "${db_pass}" ]]; then
    echo "[ERROR] Incomplete DB config for ${svc} in ${ENV_FILE}" >&2
    exit 1
  fi
  libpq_url="$(jdbc_to_libpq "${jdbc_url}")"
  dump_file="${OUT_DIR}/${db_lower}.dump"

  PGUSER="${db_user}" PGPASSWORD="${db_pass}" pg_dump --format=custom --no-owner --no-acl --file="${dump_file}" "${libpq_url}"
  toc_lines="$(pg_restore --list "${dump_file}" | grep -c -v '^;' || true)"
  if (( toc_lines == 0 )); then
    echo "[ERROR] Backup archive ${dump_file} contains 0 TOC entries." >&2
    exit 1
  fi
  checksum="$(sha256sum "${dump_file}" | awk '{print $1}')"
  manifest_entries+=("    \"${db_lower}\": {\"file\": \"${db_lower}.dump\", \"sha256\": \"${checksum}\", \"tocEntries\": ${toc_lines}}")
  echo "[OK] ${db_lower}: dumped & verified (${toc_lines} TOC entries, sha256=${checksum:0:12}...)"
done

{
  echo "{"
  echo "  \"createdAtUtc\": \"${TIMESTAMP}\","
  echo "  \"databases\": {"
  for i in "${!manifest_entries[@]}"; do
    comma=","
    if (( i == ${#manifest_entries[@]} - 1 )); then comma=""; fi
    echo "${manifest_entries[$i]}${comma}"
  done
  echo "  }"
  echo "}"
} > "${OUT_DIR}/backup-manifest.json"

run_isolated_restore_drill() {
  local dump_path="$1"
  local drill_container="hc-restore-drill-${RUN_ID}"
  local drill_db="hc_drill_${TIMESTAMP}_${$}"
  local drill_user="hc_drill"
  local drill_pass="drill-${RUN_ID}"

  cleanup_drill() {
    if [[ -n "${CREATED_DRILL_CONTAINER:-}" ]]; then
      docker rm -f "${CREATED_DRILL_CONTAINER}" >/dev/null 2>&1 || true
      CREATED_DRILL_CONTAINER=""
    fi
  }
  trap cleanup_drill EXIT RETURN

  echo "[INFO] Starting isolated disposable PostgreSQL container '${drill_container}' (--network none, no published ports)..."
  docker run -d \
    --name "${drill_container}" \
    --network none \
    -e "POSTGRES_USER=${drill_user}" \
    -e "POSTGRES_PASSWORD=${drill_pass}" \
    -e "POSTGRES_DB=${drill_db}" \
    "${DRILL_PG_IMAGE}" >/dev/null
  CREATED_DRILL_CONTAINER="${drill_container}"

  # Verify container identity before any restore command executes
  local net_mode
  net_mode="$(docker inspect --format '{{.HostConfig.NetworkMode}}' "${CREATED_DRILL_CONTAINER}")"
  if [[ "${net_mode}" != "none" ]]; then
    echo "[ERROR] Refused: disposable container '${CREATED_DRILL_CONTAINER}' is not network-isolated (NetworkMode=${net_mode})." >&2
    return 1
  fi

  local ready=0
  for _ in $(seq 1 30); do
    if docker exec "${CREATED_DRILL_CONTAINER}" pg_isready -U "${drill_user}" -d "${drill_db}" >/dev/null 2>&1; then
      ready=1
      break
    fi
    sleep 1
  done
  if (( ready == 0 )); then
    echo "[ERROR] Disposable PostgreSQL container '${CREATED_DRILL_CONTAINER}' did not become ready in time." >&2
    return 1
  fi

  docker cp "${dump_path}" "${CREATED_DRILL_CONTAINER}:/tmp/drill.dump"
  docker exec -e "PGPASSWORD=${drill_pass}" "${CREATED_DRILL_CONTAINER}" \
    pg_restore --clean --if-exists --no-owner --no-acl --single-transaction \
      -U "${drill_user}" -d "${drill_db}" /tmp/drill.dump

  local restored_tables
  restored_tables="$(docker exec -e "PGPASSWORD=${drill_pass}" "${CREATED_DRILL_CONTAINER}" \
    psql -U "${drill_user}" -d "${drill_db}" -Atc \
    "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')")"
  if [[ -z "${restored_tables}" ]] || (( restored_tables <= 0 )); then
    echo "[ERROR] Isolated restore completed with 0 user tables in '${drill_db}'." >&2
    return 1
  fi
  echo "[OK] Isolated restore drill verified (${restored_tables} user tables restored in disposable '${drill_db}')."
}

if [[ "${ISOLATED_RESTORE_DRILL}" == "true" ]]; then
  run_isolated_restore_drill "${OUT_DIR}/household_db.dump"
fi

echo "[OK] S22 backup & integrity verification complete: ${OUT_DIR}/backup-manifest.json"
