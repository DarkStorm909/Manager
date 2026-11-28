#!/usr/bin/env bash
# One-time setup inside Termux (Android).
set -euo pipefail
echo "Installing system packages (aria2, ffmpeg, python)…"
pkg update -y
pkg install -y python aria2 ffmpeg termux-api

echo
echo "Done. Kestrel will now be able to download links, torrents and media."
echo "Next (on this phone): ./run.sh"
echo "Or (share on trusted Wi-Fi): ./mobile.sh"
