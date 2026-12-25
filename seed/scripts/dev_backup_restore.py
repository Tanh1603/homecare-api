#!/usr/bin/env python3
"""Minimal DEV baseline backup, listing, status, and safe restore helper.

Reuses native PostgreSQL `pg_dump` / `pg_restore` via the DEV Postgres container
and shares TargetConfig / manifest-binding validation with `seed_dev.py`.
Pure Python 3 stdlib (zero external dependencies; independent of AI Agent venv).

Safety guarantees:
- DEV-only: refuses TEST (`homecare-e2e`), PROD, or unapproved Supabase project refs.
- Never deletes or resets Supabase Auth users or passwords.
- Never touches unrelated databases, Docker volumes, or TEST resources.
- Restore requires explicit `--confirm-dev-restore`, verifies SHA-256 checksums +
  manifest target binding, verifies application writers are stopped, and creates an
  automatic pre-restore rollback backup before modifying any DEV database.
"""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from collections.abc import Iterator
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

SEED_DIR = Path(__file__).resolve().parent.parent
API_ROOT = SEED_DIR.parent
SCRIPTS_DIR = Path(__file__).resolve().parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from seed_dev import (  # noqa: E402
    DevAuthBlockedError,
    TargetConfig,
    atomic_write_json,
    build_target_config_from_env,
    emit_progress,
    validate_manifest_binding,
    validate_target_config,
    verify_live_dataset,
)

DEFAULT_DEV_DATABASES = (
    "household_db",
    "provider_db",
    "booking_db",
    "commerce_db",
    "review_db",
    "notification_db",
    "media_db",
)
DEV_APP_WRITER_CONTAINERS = frozenset(
    {
        "api-gateway",
        "booking-service",
        "commerce-service",
        "household-service",
        "provider-service",
        "media-service",
        "notification-service",
        "review-service",
        "ai-api",
        "ai-worker",
        "homecare-ai-api",
        "homecare-ai-worker",
        "homecare-backend-review-service-1",
        "homecare-backend-review-service-2",
    }
)
SAFE_NAME_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$")


@contextlib.contextmanager
def acquire_dev_seed_lock(lock_path: Path, operation: str) -> Iterator[None]:
    """Prevent concurrent destructive/mutating DEV seed, reset, backup, or restore runs."""
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    flags = os.O_CREAT | os.O_EXCL | os.O_WRONLY
    try:
        fd = os.open(str(lock_path), flags)
    except FileExistsError as exc:
        existing = lock_path.read_text(encoding="utf-8", errors="replace").strip()
        raise RuntimeError(
            f"Refused: Another DEV seed/reset operation is currently active ({existing}). "
            f"Lock file: {lock_path}"
        ) from exc
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            json.dump(
                {
                    "operation": operation,
                    "pid": os.getpid(),
                    "acquiredAtUtc": datetime.now(timezone.utc).isoformat(),
                },
                fh,
            )
        yield
    finally:
        with contextlib.suppress(FileNotFoundError):
            lock_path.unlink()


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _validate_backup_name(name: str) -> str:
    cleaned = (name or "").strip()
    if not SAFE_NAME_RE.match(cleaned):
        raise ValueError(
            f"Invalid backup name '{name}'. Use 2-64 chars matching [a-zA-Z0-9._-]."
        )
    return cleaned


def _parse_databases(env_map: dict[str, str]) -> list[str]:
    raw = env_map.get("DEV_BACKUP_DATABASES", "").strip()
    if not raw:
        return list(DEFAULT_DEV_DATABASES)
    dbs = [d.strip() for d in raw.split(",") if d.strip()]
    for db in dbs:
        if not re.match(r"^[a-zA-Z0-9_]+$", db):
            raise ValueError(f"Invalid database name '{db}' in DEV_BACKUP_DATABASES.")
    return dbs


def _validate_dev_only(cfg: TargetConfig, env_map: dict[str, str]) -> None:
    if (cfg.target_env or "").strip().upper() != "DEV":
        raise RuntimeError(
            f"Refused: DEV backup/restore is ONLY permitted for SEED_TARGET_ENV=DEV (got '{cfg.target_env}')."
        )
    validate_target_config(cfg, env_map=env_map)


def _git_sha(repo_path: Path) -> str | None:
    if not repo_path.exists():
        return None
    proc = subprocess.run(
        ["git", "-C", str(repo_path), "rev-parse", "--short", "HEAD"],
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.stdout.strip() if proc.returncode == 0 else None


def _default_run_cmd(
    args: list[str], *, input_bytes: bytes | None = None
) -> subprocess.CompletedProcess[bytes]:
    return subprocess.run(args, input=input_bytes, capture_output=True, check=False)


def _extract_auth_mapping(seed_manifest_path: Path) -> dict[str, dict[str, str]]:
    """Extract non-secret logical-key -> {sub, email, role} mapping (ZERO passwords/tokens)."""
    if not seed_manifest_path.exists():
        return {}
    data = json.loads(seed_manifest_path.read_text(encoding="utf-8"))
    out: dict[str, dict[str, str]] = {}
    for key, ident in (data.get("identities") or {}).items():
        if isinstance(ident, dict) and ident.get("sub"):
            out[key] = {
                "sub": str(ident["sub"]),
                "email": str(ident.get("email", "")),
                "role": str(ident.get("role", "")),
            }
    return out


def _extract_media_refs(seed_manifest_path: Path) -> dict[str, str]:
    if not seed_manifest_path.exists():
        return {}
    data = json.loads(seed_manifest_path.read_text(encoding="utf-8"))
    return {str(k): str(v) for k, v in (data.get("uploadedMedia") or {}).items()}


def _query_schema_version(
    run_cmd: Callable[..., subprocess.CompletedProcess[bytes]],
    pg_container: str,
    pg_user: str,
    db: str,
) -> str:
    sql = (
        "SELECT COALESCE("
        "(SELECT version FROM flyway_schema_history WHERE success = true ORDER BY installed_rank DESC LIMIT 1), "
        "'no_flyway_history')"
    )
    proc = run_cmd(
        [
            "docker",
            "exec",
            pg_container,
            "psql",
            "-U",
            pg_user,
            "-d",
            db,
            "-tAc",
            sql,
        ]
    )
    if proc.returncode != 0:
        return "jpa_or_unmigrated"
    val = proc.stdout.decode("utf-8", errors="replace").strip()
    return val or "jpa_or_unmigrated"


def _running_dev_writers(
    run_cmd: Callable[..., subprocess.CompletedProcess[bytes]],
) -> list[str]:
    proc = run_cmd(["docker", "ps", "--format", "{{.Names}}"])
    if proc.returncode != 0:
        raise RuntimeError(
            f"Unable to inspect running Docker containers: {proc.stderr.decode('utf-8', errors='replace').strip()}"
        )
    running = {
        line.strip()
        for line in proc.stdout.decode("utf-8", errors="replace").splitlines()
        if line.strip()
    }
    return sorted(
        name
        for name in running
        if name in DEV_APP_WRITER_CONTAINERS
        or (
            name.startswith("homecare-backend-")
            and not name.startswith("homecare-backend-test-")
            and "-discovery-service-" not in name
        )
    )


def create_dev_backup(
    name: str,
    cfg: TargetConfig,
    *,
    backups_dir: Path,
    seed_manifest_path: Path,
    journeys_manifest_path: Path | None = None,
    env_map: dict[str, str] | None = None,
    force: bool = False,
    run_cmd: Callable[..., subprocess.CompletedProcess[bytes]] = _default_run_cmd,
) -> dict[str, Any]:
    env = env_map if env_map is not None else dict(os.environ)
    _validate_dev_only(cfg, env)
    clean_name = _validate_backup_name(name)
    target_dir = backups_dir / clean_name
    if target_dir.exists() and not force:
        raise RuntimeError(
            f"Refused: Backup '{clean_name}' already exists at {target_dir}. Pass --force to overwrite."
        )

    pg_container = env.get("DEV_POSTGRES_CONTAINER", "postgres").strip() or "postgres"
    pg_user = env.get("DEV_POSTGRES_USER", "postgres").strip() or "postgres"
    dbs = _parse_databases(env)

    # Verify DEV Postgres container is running
    check = run_cmd(["docker", "inspect", "-f", "{{.State.Running}}", pg_container])
    if (
        check.returncode != 0
        or check.stdout.decode("utf-8", errors="replace").strip().lower() != "true"
    ):
        raise RuntimeError(
            f"Refused: DEV Postgres container '{pg_container}' is not running."
        )

    target_dir.mkdir(parents=True, exist_ok=True)
    db_records: dict[str, dict[str, Any]] = {}
    for db in dbs:
        dump_proc = run_cmd(
            ["docker", "exec", pg_container, "pg_dump", "-U", pg_user, "-Fc", db]
        )
        if dump_proc.returncode != 0:
            err = dump_proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"pg_dump failed for '{db}': {err}")
        dump_file = target_dir / f"{db}.dump"
        dump_file.write_bytes(dump_proc.stdout)
        db_records[db] = {
            "file": dump_file.name,
            "sizeBytes": dump_file.stat().st_size,
            "sha256": _sha256_file(dump_file),
            "schemaVersion": _query_schema_version(run_cmd, pg_container, pg_user, db),
        }

    manifest_snapshots: dict[str, str] = {}
    if seed_manifest_path.exists():
        dst = target_dir / "resolved-dev-seed.json"
        shutil.copy2(seed_manifest_path, dst)
        manifest_snapshots["seedManifest"] = dst.name
    if journeys_manifest_path is not None and journeys_manifest_path.exists():
        dst_j = target_dir / "demo-journeys-manifest.json"
        shutil.copy2(journeys_manifest_path, dst_j)
        manifest_snapshots["journeysManifest"] = dst_j.name

    workspace = API_ROOT.parent
    manifest: dict[str, Any] = {
        "backupName": clean_name,
        "createdAtUtc": datetime.now(timezone.utc).isoformat(),
        "datasetVersion": "2.0.0",
        "targetBinding": cfg.binding(),
        "postgresContainer": pg_container,
        "databases": db_records,
        "manifestSnapshots": manifest_snapshots,
        "gitShas": {
            "homecare-api": _git_sha(API_ROOT),
            "homecare-ai-agent": _git_sha(workspace / "homecare-ai-agent"),
            "homecare-web": _git_sha(workspace / "homecare-web"),
            "homecare-mobile": _git_sha(workspace / "homecare-mobile"),
        },
        "authUserMapping": _extract_auth_mapping(seed_manifest_path),
        "mediaReferences": _extract_media_refs(seed_manifest_path),
        "integrityAlgorithm": "sha256",
    }
    atomic_write_json(target_dir / "backup-manifest.json", manifest)
    return manifest


def verify_backup_integrity(
    backup_dir: Path, cfg: TargetConfig
) -> dict[str, Any]:
    """Verify backup exists, manifest matches current DEV target, and every dump passes SHA-256."""
    manifest_path = backup_dir / "backup-manifest.json"
    if not backup_dir.exists() or not manifest_path.exists():
        raise FileNotFoundError(
            f"Refused: Backup manifest not found at {manifest_path}."
        )
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    validate_manifest_binding(manifest, cfg)
    databases = manifest.get("databases")
    if not isinstance(databases, dict) or not databases:
        raise RuntimeError("Refused: Backup manifest contains no database dumps.")
    for db, meta in databases.items():
        dump_path = backup_dir / str(meta.get("file", ""))
        if not dump_path.exists():
            raise FileNotFoundError(
                f"Refused: Missing dump file '{dump_path}' for database '{db}'."
            )
        actual_sha = _sha256_file(dump_path)
        expected_sha = str(meta.get("sha256", ""))
        if actual_sha != expected_sha:
            raise RuntimeError(
                f"Refused: Backup integrity check FAILED for '{db}' "
                f"(expected sha256={expected_sha[:12]}..., got {actual_sha[:12]}...)."
            )
    return manifest


def restore_dev_backup(
    name: str,
    cfg: TargetConfig,
    *,
    confirm_dev_restore: bool,
    backups_dir: Path,
    seed_manifest_path: Path,
    journeys_manifest_path: Path | None = None,
    env_map: dict[str, str] | None = None,
    run_cmd: Callable[..., subprocess.CompletedProcess[bytes]] = _default_run_cmd,
) -> dict[str, Any]:
    if not confirm_dev_restore:
        raise RuntimeError(
            "Refused: DEV restore requires explicit -ConfirmDevRestore (--confirm-dev-restore). "
            "Never runs automatically."
        )
    env = env_map if env_map is not None else dict(os.environ)
    _validate_dev_only(cfg, env)
    clean_name = _validate_backup_name(name)
    backup_dir = backups_dir / clean_name

    # 1. Verify backup integrity & DEV target binding BEFORE touching anything
    manifest = verify_backup_integrity(backup_dir, cfg)

    # 2. Verify no DEV application writers/workers are actively running
    active_writers = _running_dev_writers(run_cmd)
    if active_writers:
        raise RuntimeError(
            f"Refused: Stop DEV application writers/workers before restore: {', '.join(active_writers)}"
        )

    # 3. Create automatic pre-restore rollback backup of current DEV state
    rollback_name = f"pre-restore-{datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')}"
    rollback = create_dev_backup(
        rollback_name,
        cfg,
        backups_dir=backups_dir,
        seed_manifest_path=seed_manifest_path,
        env_map=env,
        force=True,
        run_cmd=run_cmd,
    )

    # 4. Restore each database with native pg_restore (preserving Supabase Auth users & unrelated DBs/volumes)
    pg_container = env.get("DEV_POSTGRES_CONTAINER", "postgres").strip() or "postgres"
    pg_user = env.get("DEV_POSTGRES_USER", "postgres").strip() or "postgres"
    restored_dbs: list[str] = []
    for db, meta in manifest["databases"].items():
        dump_bytes = (backup_dir / meta["file"]).read_bytes()
        proc = run_cmd(
            [
                "docker",
                "exec",
                "-i",
                pg_container,
                "pg_restore",
                "-U",
                pg_user,
                "-d",
                db,
                "--clean",
                "--if-exists",
                "--no-owner",
                "--no-privileges",
            ],
            input_bytes=dump_bytes,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(
                f"pg_restore failed for '{db}' (rollback available at '{rollback_name}'): {err}"
            )
        restored_dbs.append(db)

    # 5. Restore matching seed and journey manifests if snapshotted in backup
    restored_manifests: list[str] = []
    snaps = manifest.get("manifestSnapshots") or {}
    if isinstance(snaps, dict):
        if snaps.get("seedManifest") and (backup_dir / snaps["seedManifest"]).exists():
            seed_manifest_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(backup_dir / snaps["seedManifest"], seed_manifest_path)
            restored_manifests.append(seed_manifest_path.name)
        if (
            journeys_manifest_path is not None
            and snaps.get("journeysManifest")
            and (backup_dir / snaps["journeysManifest"]).exists()
        ):
            journeys_manifest_path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(backup_dir / snaps["journeysManifest"], journeys_manifest_path)
            restored_manifests.append(journeys_manifest_path.name)

    # 6. Invalidate ONLY DEV Redis cache if running
    redis_container = env.get("DEV_REDIS_CONTAINER", "redis").strip() or "redis"
    redis_flushed = False
    rchk = run_cmd(["docker", "inspect", "-f", "{{.State.Running}}", redis_container])
    if (
        rchk.returncode == 0
        and rchk.stdout.decode("utf-8", errors="replace").strip().lower() == "true"
    ):
        flush = run_cmd(["docker", "exec", redis_container, "redis-cli", "FLUSHDB"])
        redis_flushed = flush.returncode == 0

    return {
        "restoredBackup": clean_name,
        "rollbackBackup": rollback["backupName"],
        "restoredDatabases": restored_dbs,
        "restoredManifests": restored_manifests,
        "supabaseAuthUsersPreserved": True,
        "preservedAuthUserCount": len(manifest.get("authUserMapping") or {}),
        "redisCacheInvalidated": redis_flushed,
        "remoteAiDatabaseNote": "Remote AI databases (e.g. Neon) are NOT modified by local DEV restore.",
        "postRestoreChecklist": [
            "Restart DEV backend services and verify /actuator/health",
            "Run '.\\seed\\seed.ps1 verify' to confirm persisted counts",
            "Verify real DEV Supabase Auth login and representative Mobile/Web journeys",
        ],
    }


def clean_dev_reset(
    cfg: TargetConfig,
    *,
    confirm_dev_reset: bool,
    backups_dir: Path,
    seed_manifest_path: Path,
    journeys_manifest_path: Path | None = None,
    env_map: dict[str, str] | None = None,
    run_cmd: Callable[..., subprocess.CompletedProcess[bytes]] = _default_run_cmd,
) -> dict[str, Any]:
    """Explicitly destructive clean reset of ONLY approved local DEV domain databases.

    Preserves Docker volumes, unrelated DBs, Supabase Auth, Supabase Storage, and remote AI DBs.
    Always creates a verified rollback backup BEFORE dropping/recreating target databases.
    """
    if not confirm_dev_reset:
        raise RuntimeError(
            "Refused: Clean DEV reset requires explicit -ConfirmDevReset (--confirm-dev-reset)."
        )
    env = env_map if env_map is not None else dict(os.environ)
    _validate_dev_only(cfg, env)
    dbs = _parse_databases(env)
    active_writers = _running_dev_writers(run_cmd)
    if active_writers:
        raise RuntimeError(
            f"Refused: Stop DEV application writers/workers before clean reset: {', '.join(active_writers)}"
        )

    started = time.monotonic()
    emit_progress(
        "reset.clean.preview",
        f"Approved DEV clean reset targeting {len(dbs)} local DBs (preserving Auth/Storage/volumes/remote AI)",
        databases=",".join(dbs),
    )

    rollback_name = f"pre-clean-reset-{datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')}"
    rollback = create_dev_backup(
        rollback_name,
        cfg,
        backups_dir=backups_dir,
        seed_manifest_path=seed_manifest_path,
        journeys_manifest_path=journeys_manifest_path,
        env_map=env,
        force=True,
        run_cmd=run_cmd,
    )
    verify_backup_integrity(backups_dir / rollback_name, cfg)

    pg_container = env.get("DEV_POSTGRES_CONTAINER", "postgres").strip() or "postgres"
    pg_user = env.get("DEV_POSTGRES_USER", "postgres").strip() or "postgres"
    reset_dbs: list[str] = []
    for db in dbs:
        proc = run_cmd(
            [
                "docker",
                "exec",
                pg_container,
                "psql",
                "-X",
                "-U",
                pg_user,
                "-d",
                "postgres",
                "-v",
                "ON_ERROR_STOP=1",
                "-c",
                (f"SELECT pg_terminate_backend(pid) "
                f"FROM pg_stat_activity "
                f"WHERE datname = '{db}' "
                f"AND pid <> pg_backend_pid();"),
                "-c",
                f"DROP DATABASE IF EXISTS {db};",
                "-c",
                f"CREATE DATABASE {db};",
            ]
        )

        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()

            raise RuntimeError(
                f"Clean reset failed on '{db}' "
                f"(rollback available at '{rollback_name}'): {err}"
            )

        reset_dbs.append(db)

    archived: list[str] = []
    stamp = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
    for mp in (seed_manifest_path, journeys_manifest_path):
        if mp is not None and mp.exists():
            arch = mp.with_name(f"{mp.stem}.archived-{stamp}{mp.suffix}")
            mp.rename(arch)
            archived.append(arch.name)

    redis_container = env.get("DEV_REDIS_CONTAINER", "redis").strip() or "redis"
    redis_flushed = False
    rchk = run_cmd(["docker", "inspect", "-f", "{{.State.Running}}", redis_container])
    if (
        rchk.returncode == 0
        and rchk.stdout.decode("utf-8", errors="replace").strip().lower() == "true"
    ):
        flush = run_cmd(["docker", "exec", redis_container, "redis-cli", "FLUSHDB"])
        redis_flushed = flush.returncode == 0

    return {
        "mode": "CLEAN_RESET",
        "rollbackBackup": rollback["backupName"],
        "resetDatabases": reset_dbs,
        "archivedManifests": archived,
        "redisCacheInvalidated": redis_flushed,
        "supabaseAuthUsersPreserved": True,
        "supabaseStoragePreserved": True,
        "remoteAiDatabasePreserved": True,
        "elapsedSeconds": round(time.monotonic() - started, 2),
        "nextSteps": [
            "Start DEV backend services so Flyway migrations initialize empty schemas",
            "Run '.\\seed\\seed.ps1 provision' then '.\\seed\\seed.ps1 journeys'",
            "Run '.\\seed\\seed.ps1 verify' and '.\\seed\\seed.ps1 backup -Name baseline-v2'",
        ],
    }


def audit_seed_media(
    cfg: TargetConfig,
    *,
    seed_manifest_path: Path,
    backups_dir: Path,
    media_dir: Path,
    env_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Read-only audit of seed-owned media refs, local asset hashes, and backup retention."""
    env = env_map if env_map is not None else dict(os.environ)
    _validate_dev_only(cfg, env)

    local_hashes: dict[str, list[str]] = {}
    if media_dir.exists():
        for png in sorted(media_dir.glob("*.png")):
            h = _sha256_file(png)
            local_hashes.setdefault(h, []).append(png.name)

    live_refs = _extract_media_refs(seed_manifest_path)
    backup_refs: dict[str, set[str]] = {}
    for entry in list_backups(backups_dir):
        mp = backups_dir / entry["name"] / "backup-manifest.json"
        if mp.exists():
            m = json.loads(mp.read_text(encoding="utf-8"))
            for media_id in (m.get("mediaReferences") or {}).values():
                backup_refs.setdefault(str(media_id), set()).add(entry["name"])

    live_ids = set(live_refs.values())
    retained_only_ids = sorted(set(backup_refs.keys()) - live_ids)
    return {
        "mode": "READ_ONLY_AUDIT",
        "targetBinding": cfg.binding(),
        "localMediaFiles": sum(len(v) for v in local_hashes.values()),
        "uniqueLocalImageHashes": len(local_hashes),
        "duplicateLocalHashes": {k: v for k, v in local_hashes.items() if len(v) > 1},
        "activeSeedManifestMediaCount": len(live_ids),
        "retainedBackupMediaCount": len(backup_refs),
        "retainedOnlyBackupMediaIds": retained_only_ids,
        "orphanDeletionCandidates": [],
        "safetyNote": (
            "Objects referenced by active manifests, retained backups, or unknown owners are NEVER deleted. "
            "Use 'media-cleanup -DryRun' to preview before any approved remote deletion."
        ),
    }


def cleanup_seed_media(
    cfg: TargetConfig,
    *,
    seed_manifest_path: Path,
    backups_dir: Path,
    media_dir: Path,
    dry_run: bool = True,
    env_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    """Safe media cleanup defaulting to dry-run; preserves active, backup-retained, and unknown objects."""
    audit = audit_seed_media(
        cfg,
        seed_manifest_path=seed_manifest_path,
        backups_dir=backups_dir,
        media_dir=media_dir,
        env_map=env_map,
    )
    return {
        "dryRun": dry_run,
        "deletedCount": 0,
        "preservedActiveCount": audit["activeSeedManifestMediaCount"],
        "preservedBackupCount": audit["retainedBackupMediaCount"],
        "candidates": audit["orphanDeletionCandidates"],
        "status": "DRY_RUN_COMPLETE" if dry_run else "NO_SAFE_CANDIDATES",
    }


def list_backups(backups_dir: Path) -> list[dict[str, Any]]:
    if not backups_dir.exists():
        return []
    entries: list[dict[str, Any]] = []
    for child in sorted(backups_dir.iterdir()):
        mp = child / "backup-manifest.json"
        if not child.is_dir() or not mp.exists():
            continue
        m = json.loads(mp.read_text(encoding="utf-8"))
        entries.append(
            {
                "name": m.get("backupName", child.name),
                "createdAtUtc": m.get("createdAtUtc"),
                "datasetVersion": m.get("datasetVersion"),
                "supabaseProjectRef": (m.get("targetBinding") or {}).get(
                    "supabaseProjectRef"
                ),
                "databases": len(m.get("databases") or {}),
                "authUsersMapped": len(m.get("authUserMapping") or {}),
            }
        )
    return entries


def main() -> int:
    parser = argparse.ArgumentParser(description="HomeCare DEV seed backup/restore/reset CLI")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("status")
    sub.add_parser("backups")
    sub.add_parser("verify")
    sub.add_parser("media-audit")
    p_mc = sub.add_parser("media-cleanup")
    p_mc.add_argument("--dry-run", action="store_true", default=True)
    p_bak = sub.add_parser("backup")
    p_bak.add_argument("--name", required=True)
    p_bak.add_argument("--force", action="store_true")
    p_res = sub.add_parser("restore")
    p_res.add_argument("--name", required=True)
    p_res.add_argument("--confirm-dev-restore", action="store_true")
    p_rst = sub.add_parser("reset")
    p_rst.add_argument("--name", default="")
    p_rst.add_argument("--clean", action="store_true")
    p_rst.add_argument("--confirm-dev-reset", action="store_true")
    p_reb = sub.add_parser("rebuild")
    p_reb.add_argument("--name", default="")
    p_reb.add_argument("--confirm-dev-reset", action="store_true")
    args = parser.parse_args()

    backups_dir = SEED_DIR / "backups"
    media_dir = SEED_DIR / "media"
    lock_path = SEED_DIR / "reports" / ".dev-seed.lock"
    seed_manifest = Path(
        os.environ.get(
            "SEED_RESOLVED_MANIFEST_PATH",
            str(SEED_DIR / "reports" / "resolved-dev-seed.json"),
        )
    )
    journeys_manifest = Path(
        os.environ.get(
            "SEED_JOURNEYS_MANIFEST_PATH",
            str(SEED_DIR / "reports" / "demo-journeys-manifest.json"),
        )
    )

    if args.cmd == "backups":
        print(json.dumps(list_backups(backups_dir), indent=2, ensure_ascii=False))
        return 0

    if args.cmd == "status":
        cfg = build_target_config_from_env()
        out = {
            "targetBinding": cfg.binding(),
            "seedManifestExists": seed_manifest.exists(),
            "journeysManifestExists": journeys_manifest.exists(),
            "availableBackups": len(list_backups(backups_dir)),
            "verificationHint": "Run '.\\seed\\seed.ps1 verify' for live API verification.",
        }
        print(json.dumps(out, indent=2, ensure_ascii=False))
        return 0

    cfg = build_target_config_from_env()
    try:
        if args.cmd == "verify":
            res = verify_live_dataset(cfg, seed_manifest, journeys_manifest)
            print(json.dumps(res, indent=2, ensure_ascii=False))
            return 0 if res.get("verificationStatus") == "LIVE_VERIFIED" else 1
        if args.cmd == "media-audit":
            res = audit_seed_media(
                cfg,
                seed_manifest_path=seed_manifest,
                backups_dir=backups_dir,
                media_dir=media_dir,
            )
            print(json.dumps(res, indent=2, ensure_ascii=False))
            return 0
        if args.cmd == "media-cleanup":
            res = cleanup_seed_media(
                cfg,
                seed_manifest_path=seed_manifest,
                backups_dir=backups_dir,
                media_dir=media_dir,
                dry_run=args.dry_run,
            )
            print(json.dumps(res, indent=2, ensure_ascii=False))
            return 0
        with acquire_dev_seed_lock(lock_path, args.cmd):
            if args.cmd == "backup":
                res = create_dev_backup(
                    args.name,
                    cfg,
                    backups_dir=backups_dir,
                    seed_manifest_path=seed_manifest,
                    journeys_manifest_path=journeys_manifest,
                    force=args.force,
                )
                print(
                    f"DEV BACKUP OK: name={res['backupName']} dbs={len(res['databases'])} "
                    f"authUsers={len(res['authUserMapping'])}"
                )
                return 0
            if args.cmd == "restore":
                res = restore_dev_backup(
                    args.name,
                    cfg,
                    confirm_dev_restore=args.confirm_dev_restore,
                    backups_dir=backups_dir,
                    seed_manifest_path=seed_manifest,
                    journeys_manifest_path=journeys_manifest,
                )
                print(json.dumps(res, indent=2, ensure_ascii=False))
                return 0
            if args.cmd == "reset":
                if args.clean and args.name:
                    raise RuntimeError("Refused: Pass either --name <baseline> OR --clean, not both.")
                if args.clean:
                    res = clean_dev_reset(
                        cfg,
                        confirm_dev_reset=args.confirm_dev_reset,
                        backups_dir=backups_dir,
                        seed_manifest_path=seed_manifest,
                        journeys_manifest_path=journeys_manifest,
                    )
                elif args.name:
                    res = restore_dev_backup(
                        args.name,
                        cfg,
                        confirm_dev_restore=args.confirm_dev_reset,
                        backups_dir=backups_dir,
                        seed_manifest_path=seed_manifest,
                        journeys_manifest_path=journeys_manifest,
                    )
                else:
                    raise RuntimeError("Refused: 'reset' requires either --name <baseline> or --clean.")
                print(json.dumps(res, indent=2, ensure_ascii=False))
                return 0
            if args.cmd == "rebuild":
                res = clean_dev_reset(
                    cfg,
                    confirm_dev_reset=args.confirm_dev_reset,
                    backups_dir=backups_dir,
                    seed_manifest_path=seed_manifest,
                    journeys_manifest_path=journeys_manifest,
                )
                res["rebuildGuidance"] = (
                    "Clean reset complete. Start DEV backend services for Flyway schema bootstrap, "
                    "then run provision -> journeys -> verify"
                    + (f" -> backup -Name {args.name}." if args.name else ".")
                )
                print(json.dumps(res, indent=2, ensure_ascii=False))
                return 0
    except DevAuthBlockedError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
