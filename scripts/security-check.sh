#!/usr/bin/env bash
set -euo pipefail

# Unified local and CI security scanner for Discord-Bot.
# Usage:
#   ./scripts/security-check.sh                 # Full repo scan: gitleaks + semgrep + trivy fs (requires warm ~/.m2)
#   ./scripts/security-check.sh --staged        # Fast pre-commit secret scan on staged changes
#   ./scripts/security-check.sh --pre-push      # Pre-push scan: gitleaks + semgrep + trivy fs (skips pom.xml if ~/.m2 is cold)
#   ./scripts/security-check.sh --gitleaks      # Secret scan only
#   ./scripts/security-check.sh --semgrep       # SAST scan only
#   ./scripts/security-check.sh --trivy-fs      # Dependency + Dockerfile CVE/misconfig scan (offline against warm ~/.m2)
#   ./scripts/security-check.sh --image <ref>   # Scan a built candidate container image with trivy

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

RUN_GITLEAKS=0
RUN_STAGED=0
RUN_SEMGREP=0
RUN_TRIVY_FS=0
TRIVY_SKIP_POM=0
IMAGE_REF=""

if [ "$#" -eq 0 ]; then
  RUN_GITLEAKS=1
  RUN_SEMGREP=1
  RUN_TRIVY_FS=1
else
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --staged)
        RUN_STAGED=1
        shift
        ;;
      --pre-push)
        RUN_GITLEAKS=1
        RUN_SEMGREP=1
        RUN_TRIVY_FS=1
        TRIVY_SKIP_POM=1
        shift
        ;;
      --gitleaks)
        RUN_GITLEAKS=1
        shift
        ;;
      --semgrep)
        RUN_SEMGREP=1
        shift
        ;;
      --trivy-fs)
        RUN_TRIVY_FS=1
        shift
        ;;
      --image)
        IMAGE_REF="${2:-}"
        if [ -z "$IMAGE_REF" ]; then
          echo "Missing image reference for --image" >&2
          exit 2
        fi
        shift 2
        ;;
      *)
        echo "Unknown argument: $1" >&2
        exit 2
        ;;
    esac
  done
fi

require_cmd() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "$1 is required on PATH" >&2
    exit 1
  fi
}

if [ "$RUN_STAGED" -eq 1 ]; then
  require_cmd gitleaks
  gitleaks protect --staged --redact --no-banner
fi

if [ "$RUN_GITLEAKS" -eq 1 ]; then
  require_cmd gitleaks
  if [ -d .git ] || [ -f .git ]; then
    gitleaks detect --source . --log-opts="--branches --tags HEAD" --redact --no-banner
  else
    gitleaks detect --no-git --source . --redact --no-banner
  fi
fi

if [ "$RUN_SEMGREP" -eq 1 ]; then
  require_cmd semgrep
  semgrep scan --metrics=off --error \
    --config p/java \
    --config p/typescript \
    --config p/react \
    --config p/dockerfile \
    --config p/github-actions \
    --exclude target \
    --exclude frontend/node_modules \
    --exclude e2e/node_modules \
    --exclude e2e/test-results \
    --exclude .tmp \
    .
fi

if [ "$RUN_TRIVY_FS" -eq 1 ]; then
  require_cmd trivy
  TRIVY_ARGS=(
    fs --offline-scan
    --scanners vuln,misconfig
    --severity HIGH,CRITICAL
    --ignore-unfixed
    --exit-code 1
    --skip-dirs target
    --skip-dirs frontend/node_modules
    --skip-dirs e2e/node_modules
    --skip-dirs e2e/test-results
    --skip-dirs .tmp
  )
  if [ "$TRIVY_SKIP_POM" -eq 1 ]; then
    TRIVY_ARGS+=(--skip-files pom.xml)
  fi
  trivy "${TRIVY_ARGS[@]}" .
fi

if [ -n "$IMAGE_REF" ]; then
  require_cmd trivy
  trivy image --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 "$IMAGE_REF"
fi
