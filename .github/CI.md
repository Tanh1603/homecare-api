# API CI

GitHub Actions runs `.github/workflows/ci.yml` on every pull request, push and manual dispatch. Each repository has its own workflow; paths are relative to this repository root.

The Ubuntu runner installs Java 21 and uses the committed Gradle Wrapper. It runs unit tests, the existing `integrationTest` task (PostgreSQL/RabbitMQ Testcontainers on runner-local Docker), then packages service boot JARs. No production database or deployment credentials are required.

Download `api-jars-<commit>` under **Actions → API CI → run → Artifacts** after all checks succeed. JARs are retained for 14 days. Test reports are uploaded even after failure and retained for 7 days. The jobs stop on a failed check; no deploy or migration command is configured.

For branch protection, require the `Test, integration test and package` check after the workflow has run at least once. This repository does not enable branch protection automatically.

Local equivalent on Windows, from this repository:

```powershell
.\gradlew.bat test --max-workers=2 --no-parallel
.\gradlew.bat integrationTest --max-workers=2 --no-parallel
.\gradlew.bat bootJar --max-workers=2 --no-parallel
```

Live deployment is deferred. Configure target infrastructure, runtime secrets and approval rules before adding it. Integration tests create and migrate disposable Testcontainers databases only.
