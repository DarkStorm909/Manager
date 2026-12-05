"""Entry point for the frozen Windows build (PyInstaller).

Bundled helper binaries (yt-dlp.exe, aria2c.exe, ffmpeg.exe) are placed next
to Kestrel.exe by the build workflow. Kestrel's tool discovery already honours
KESTREL_YT_DLP_PATH / KESTREL_ARIA2C_PATH / KESTREL_FFMPEG_PATH overrides
(see kestrel/config.py Settings.find_tool), so pointing those at the bundled
copies makes the single folder work with nothing else installed.
"""

import os
import sys


def _bundled(name: str) -> str | None:
    candidates: list[str] = []
    if getattr(sys, "frozen", False):
        candidates.append(os.path.join(os.path.dirname(sys.executable), name))
        meipass = getattr(sys, "_MEIPASS", None)
        if meipass:
            candidates.append(os.path.join(meipass, name))
    here = os.path.dirname(os.path.abspath(__file__))
    candidates.append(os.path.join(here, name))
    for candidate in candidates:
        if os.path.isfile(candidate):
            return candidate
    return None


for _env, _fname in (
    ("KESTREL_YT_DLP_PATH", "yt-dlp.exe"),
    ("KESTREL_ARIA2C_PATH", "aria2c.exe"),
    ("KESTREL_FFMPEG_PATH", "ffmpeg.exe"),
):
    if not os.environ.get(_env):
        _found = _bundled(_fname)
        if _found:
            os.environ[_env] = _found

from kestrel.server import main  # noqa: E402

if __name__ == "__main__":
    main()
