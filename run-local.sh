#!/usr/bin/env bash
#
# Runs the ticket-triage example against a local (free) Kev server.
#
#   ./run-local.sh
#
# Starts Kev if it is not already running, then runs the Scala app against it.
set -euo pipefail

PORT="${KEV_PORT:-8009}"
ENDPOINT="http://127.0.0.1:${PORT}"
KEV_DIR="${KEV_DIR:-/tmp/opencode/kev}"
LOG="${KEV_LOG:-/tmp/opencode/kev-server.log}"
UV="${UV_BIN:-$HOME/.pyenv/versions/3.11.3/bin/uv}"
export UV_PYTHON_INSTALL_DIR="${UV_PYTHON_INSTALL_DIR:-/tmp/opencode/uv-python}"

if curl -sf -m 5 "${ENDPOINT}/v1/models" >/dev/null 2>&1; then
  echo "==> Kev is already serving at ${ENDPOINT}"
else
  echo "==> Kev is not running; starting it (model load takes ~15-60s)..."
  if [ ! -d "${KEV_DIR}" ]; then
    git clone --depth 1 https://github.com/jaredpalmer/kev.git "${KEV_DIR}"
  fi
  cd "${KEV_DIR}"
  # Kev needs Python 3.12+; this machine's pyenv shim intercepts `uv`, so use
  # the real binary and pin the interpreter explicitly.
  "${UV}" python install 3.13
  "${UV}" sync --extra serve --python 3.13
  nohup "${UV}" run --extra serve --python 3.13 \
    python -m kev.serve --run jaredpalmer/kev-0.8b --device cpu --port "${PORT}" \
    > "${LOG}" 2>&1 &

  echo "==> waiting for the server..."
  for _ in $(seq 1 60); do
    sleep 5
    if curl -sf -m 5 "${ENDPOINT}/v1/models" >/dev/null 2>&1; then break; fi
  done
  if ! curl -sf -m 5 "${ENDPOINT}/v1/models" >/dev/null 2>&1; then
    echo "!! Kev did not come up. See ${LOG}" >&2
    exit 1
  fi
  echo "==> Kev is up."
fi

echo "==> Running the triage example..."
cd "$(dirname "$0")"
DECISION_ENDPOINT="${ENDPOINT}" \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
sbt -batch run
