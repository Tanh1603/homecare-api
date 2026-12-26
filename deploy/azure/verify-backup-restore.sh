#!/usr/bin/env bash
set -euo pipefail

# S22 — Non-destructive backup & recovery verification for the 7 HomeCare PostgreSQL databases.
# Reads DB coordinates safely from ENV_FILE without sourcing .env as Bash.
# Creates custom-format pg_dump archives + SHA-256 manifest, validates every dump with
# `pg_restore --list`, and optionally verifies restore into a disposable TEST_DB_URL.
# NEVER drops or mutates live production/dev databases.

ENV_FILE="${HOMECARE_API_ENV_FILE:-/opt/homecare/api/.env}"
BACKUP_ROOT="${HOMECARE_BACKUP_DIR:-/opt/homecare/backups}"
TEST_RESTORE_URL="${HOMECARE_VERIFY_RESTORE_DB_URL:-}"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_DIR="${BACKUP_ROOT}/${TIMESTAMP}"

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
  IFS=$'\n'
  for i in "${!manifest_entries[@]}"; do
    comma=","
    if (( i == ${#manifest_entries[@]} - 1 )); then comma=""; fi
    echo "${manifest_entries[$i]}${comma}"
  done
  echo "  }"
  echo "}"
} > "${OUT_DIR}/backup-manifest.json"

if [[ -n "${TEST_RESTORE_URL}" ]]; then
  echo "[INFO] Verifying non-destructive restore drill of household_db into disposable target..."
  pg_restore --clean --if-exists --no-owner --no-acl --single-transaction --dbname="${TEST_RESTORE_URL}" "${OUT_DIR}/household_db.dump"
  echo "[OK] Disposable restore drill succeeded."
fi

echo "[OK] S22 backup & integrity verification complete: ${OUT_DIR}/backup-manifest.json"
