# HomeCare Isolated E2E Environment

Disposable, loopback-bound (`127.0.0.1`) full-system E2E stack (`homecare-e2e`) designed to run safely alongside local DEV containers (`5432`, `5672`, `6379`, `8080`).

## Quick Start

```powershell
# 1. Verify safety preflight (fail-closed)
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 preflight

# 2. Start all 14 isolated containers (core + review + notification + ai-api + ai-worker + e2e-jwks)
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 start -Profile full

# 3. Provision real idempotent seed fixtures through the live Gateway (safe to run repeatedly)
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 seed

# 4. Run real live Gateway business E2E scenarios
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 run -Suite all

# 5. Run separated unit/integration regression suites
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 regression -Suite ai-agent

# 6. Inspect latest manifest
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 report

# 7. Guarded cleanup (removes ONLY homecare-e2e containers/networks/volumes)
powershell -NoProfile -ExecutionPolicy Bypass -File homecare-api\e2e\scripts\e2e.ps1 reset
```

## Exit Code Semantics (CI)

- `0` (`PASS`): All required selected suites passed.
- `1` (`FAIL`): One or more executed suites failed (with `-RetainOnFail`, writes `.retained-failed-run.json` lock blocking subsequent runs until `reset`).
- `2` (`BLOCKED`): One or more required suites could not execute due to missing prerequisites (e.g. `external-supabase`, `external-vnpay`) and no failure took precedence.
