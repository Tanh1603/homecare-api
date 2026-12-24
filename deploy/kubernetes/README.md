# Local Kubernetes lab
Use Docker Desktop Linux containers, k3d, kubectl and PowerShell 7. Run from deploy/kubernetes. Reserve the cluster name homecare for disposable local data. Never supply cloud credentials. Use trusted sanitized dumps only.

1. Run `./lab.ps1 bootstrap` then `./lab.ps1 verify`.
2. Optionally run `./lab.ps1 restore -Backup C:/backups/local` before the first deployment. Requires backup-manifest.json plus seven matching .dump files and empty databases. Transactions are per database. On partial failure use a fresh lab after preserving needed data.
3. Use `./lab.ps1 stop` and `./lab.ps1 start` to retain volumes. Destroy requires explicit -ConfirmDelete and discards volumes.
4. Run `python validate.py` with PyYAML. Apply additionally performs server dry-run.
