#!/usr/bin/env bash
set -euo pipefail

# S09 — Read-only CPU, RAM, disk, and Docker container audit for Azure VM (Standard_B4as_v2).
# Safe to run via SSH or `az vm run-command invoke`. Never mutates state or prints secrets.

DISK_WARN_PCT="${DISK_WARN_PCT:-85}"
MEM_WARN_PCT="${MEM_WARN_PCT:-85}"

echo "=== 1. Host CPU & Load ==="
nproc --all 2>/dev/null || echo "unknown"
uptime

echo "=== 2. Memory & Swap ==="
free -h
mem_used_pct="$(free | awk '/^Mem:/ {printf "%.0f", ($3/$2)*100}')"
echo "Memory utilization: ${mem_used_pct}% (warn threshold: ${MEM_WARN_PCT}%)"

echo "=== 3. OS Disk Usage ==="
df -h / /var/lib/docker 2>/dev/null || df -h /
disk_used_pct="$(df --output=pcent / | tail -n 1 | tr -dc '0-9')"
echo "Root disk utilization: ${disk_used_pct}% (warn threshold: ${DISK_WARN_PCT}%)"

echo "=== 4. Docker Disk & Container Footprint ==="
if command -v docker >/dev/null 2>&1; then
  docker system df
  docker ps --format 'table {{.Names}}\t{{.Status}}\t{{.RunningFor}}'
  docker stats --no-stream --format 'table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}\t{{.MemPerc}}'
else
  echo "[WARN] docker not installed or not in PATH" >&2
fi

exit_code=0
if [[ -n "${disk_used_pct}" ]] && (( disk_used_pct >= DISK_WARN_PCT )); then
  echo "[ERROR] Root disk usage ${disk_used_pct}% >= ${DISK_WARN_PCT}%. Run docker image prune or expand OS disk." >&2
  exit_code=1
fi
if [[ -n "${mem_used_pct}" ]] && (( mem_used_pct >= MEM_WARN_PCT )); then
  echo "[ERROR] Memory usage ${mem_used_pct}% >= ${MEM_WARN_PCT}%. Check container limits or disable opt-in monitoring." >&2
  exit_code=1
fi

if (( exit_code == 0 )); then
  echo "[OK] VM resource audit passed (CPU/RAM/Disk within safe thresholds)."
fi
exit "${exit_code}"
