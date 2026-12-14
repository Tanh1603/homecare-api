# HomeCare Full-System E2E Infrastructure (`homecare-api/e2e`)

## Quick Start
1. Copy `e2e/.env.e2e.example` to `e2e/.env.e2e` (gitignored).
2. Run safety preflight:
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 preflight
   ```
3. Start isolated E2E stack (ports `15432`, `16379`, `15673`, `18080`, `18000` — never collides with DEV):
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 start -Profile core
   ```
4. Validate deterministic seed & run suites:
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 seed
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 run -Suite smoke
   ```
5. Inspect report & tear down safely:
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 report
   powershell -NoProfile -ExecutionPolicy Bypass -File e2e\scripts\e2e.ps1 reset
   ```

## Safety Guarantees
- Preflight **fails closed** if `HOMECARE_ENV != E2E`, `E2E_COMPOSE_PROJECT != homecare-e2e`, or any port targets DEV (`5432/6379/5672/8080`).
- `reset` removes **only** `homecare-e2e` project containers/volumes; it never executes global Docker prune or touches DEV, DEMO, or PRODUCTION databases.
- Sibling repositories (`../homecare-mobile`, `../homecare-web`, `../homecare-ai-agent`) are never mutated or reset by the runner; their exact SHAs and dirty-tree status are recorded in `e2e/reports/<runId>/manifest.json`.
