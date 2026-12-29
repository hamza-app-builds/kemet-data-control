#!/usr/bin/env bash
set -euo pipefail

# Compatibility entry point for this legacy-upgrade branch.
# Never build the standalone app or generate a signing key from this script.
ROOT="$(cd "$(dirname "$0")" && pwd)"
exec bash "$ROOT/throttle-only/build_apk.sh" "$@"
