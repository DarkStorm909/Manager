# Third-party components

Kestrel itself is MIT licensed (see [LICENSE](LICENSE)). It **drives** several
external tools and, in the Android build, **bundles** them inside the APK. Those
tools are not covered by Kestrel's license.

| Component | Role | License | Notes |
| --- | --- | --- | --- |
| [yt-dlp](https://github.com/yt-dlp/yt-dlp) | Media page extraction | Unlicense | Public domain — redistributable freely |
| [aria2](https://github.com/aria2/aria2) | Direct, torrent and magnet downloads | GPL-2.0 | Redistributed as an unmodified binary |
| [FFmpeg](https://ffmpeg.org/legal.html) | Merging and audio extraction | LGPL-2.1+ or GPL (build-dependent) | Check the build flags used in the APK |
| [FastAPI](https://github.com/fastapi/fastapi) / [uvicorn](https://github.com/encode/uvicorn) | Web server | MIT / BSD-3-Clause | Python dependencies |
| [Starlette](https://github.com/encode/starlette) | ASGI framework | BSD-3-Clause | |
| [pydantic](https://github.com/pydantic/pydantic) | Validation | MIT | |
| [httpx](https://github.com/encode/httpx) | HTTP client | BSD-3-Clause | |
| [websockets](https://github.com/python-websockets/websockets) | Live queue updates | BSD-3-Clause | |

## Redistribution obligations

Because the Android APK **bundles** GPL-2.0 and possibly GPL FFmpeg binaries, the
APK as a whole must be redistributed in a way that satisfies those licenses:

1. **Ship the license texts.** Include the full GPL-2.0 text and the aria2 and
   FFmpeg license notices in the APK or alongside it.
2. **Provide corresponding source.** Offer the exact source used to build the
   bundled aria2 and FFmpeg binaries, at their exact versions, from a stable
   location (a link in the release notes is enough).
3. **State any modifications.** The binaries here are intended to be unmodified;
   if local patches are applied, say so and publish them.
4. **Do not imply endorsement.** Kestrel is not affiliated with, or endorsed by,
   the yt-dlp, aria2 or FFmpeg projects.

If you only run Kestrel from source on a desktop and install `aria2c`/`ffmpeg`
through your package manager, none of the above redistribution duties apply to
you — you are simply invoking programs your OS already ships.

> This file is a practical summary, not legal advice. If Kestrel is ever shipped
> commercially or through an app store, have the exact build flags and bundled
> versions reviewed.
