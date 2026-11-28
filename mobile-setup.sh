#!/usr/bin/env bash
# One-time setup inside Termux (Android).
set -euo pipefail
echo "Installing system packages (aria2, ffmpeg, python)…"
pkg update -y
pkg install -y python aria2 ffmpeg termux-api

cd "$(dirname "$0")"
if [ ! -d .venv ]; then
  python3 -m venv .venv
fi
./.venv/bin/pip install --upgrade pip
./.venv/bin/pip install -e .

echo
echo "Done. Make sure storage access is enabled (run 'termux-setup-storage' once) so downloads save to /storage/emulated/0/Download/Kestrel."
echo "Next (on this phone): ./run.sh"
echo "Or (share on trusted Wi-Fi): ./mobile.sh"
