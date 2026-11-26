#!/usr/bin/env bash
# Start Kestrel. Creates a virtualenv on first run, then just launches.
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v aria2c >/dev/null 2>&1; then
  echo "warning: aria2c not found — direct and torrent downloads will be disabled."
  echo "  macOS:         brew install aria2 ffmpeg"
  echo "  Debian/Ubuntu: sudo apt install aria2 ffmpeg"
  echo "  Windows:       winget install aria2.aria2 ffmpeg"
fi

if [ ! -d .venv ]; then
  echo "First run: creating a virtualenv and installing dependencies…"
  python3 -m venv .venv
  ./.venv/bin/pip install --quiet --upgrade pip
  ./.venv/bin/pip install --quiet -e .
fi

exec ./.venv/bin/python -m kestrel "$@"
