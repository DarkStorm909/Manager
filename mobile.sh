#!/usr/bin/env bash
# Run Kestrel so your phone (or any device on your Wi-Fi) can use it.
#   ./mobile.sh
# Then open the "open on your phone" address printed below.
set -euo pipefail
cd "$(dirname "$0")"

# Phones on the same Wi-Fi need Kestrel listening beyond loopback.
export KESTREL_ALLOW_REMOTE=1

# Leave downloads where Android's file manager can see them.
if [ -z "${KESTREL_DOWNLOAD_DIR:-}" ] && [ -d /storage/emulated/0 ]; then
  export KESTREL_DOWNLOAD_DIR=/storage/emulated/0/Download/Kestrel
fi

exec "$(dirname "$0")/run.sh" "$@"
