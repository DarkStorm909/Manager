// Kestrel IDM-Style On-Video Floating Download Button for Desktop Browsers (Chrome / Edge / Brave)
(function () {
  if (window.__kestrelDesktopIdmLoaded) return;
  window.__kestrelDesktopIdmLoaded = true;

  const MAJOR_EXTRACTOR_DOMAINS = [
    "youtube.com", "youtu.be", "instagram.com", "tiktok.com",
    "x.com", "twitter.com", "facebook.com", "fb.watch",
    "reddit.com", "vimeo.com", "dailymotion.com", "twitch.tv"
  ];

  function pickBestUrl(video) {
    const pageHost = location.hostname.toLowerCase();
    if (MAJOR_EXTRACTOR_DOMAINS.some((d) => pageHost.includes(d))) {
      return location.href;
    }
    let src = video.currentSrc || video.src || "";
    if (!src) {
      const sourceEl = video.querySelector("source");
      if (sourceEl && sourceEl.src) src = sourceEl.src;
    }
    if (!src || src.startsWith("blob:")) {
      return location.href;
    }
    return src;
  }

  const tracked = [];

  function attachIdmBar(video) {
    if (video.__kestrelIdmAttached) return;
    video.__kestrelIdmAttached = true;

    const pill = document.createElement("button");
    pill.type = "button";
    pill.textContent = "⬇ Download with Kestrel";
    pill.style.cssText = [
      "position:fixed",
      "z-index:2147483647",
      "display:none",
      "align-items:center",
      "gap:6px",
      "padding:7px 14px",
      "border-radius:999px",
      "border:1px solid rgba(255,255,255,0.35)",
      "background:linear-gradient(90deg,#9AF5E1,#4DC7E8)",
      "color:#051B17",
      "font:700 12.5px/1 -apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif",
      "box-shadow:0 6px 20px rgba(0,0,0,0.55)",
      "cursor:pointer",
      "opacity:0.94",
      "transition:transform .12s ease,opacity .12s ease"
    ].join(";");

    pill.addEventListener("mouseenter", () => {
      pill.style.opacity = "1";
      pill.style.transform = "scale(1.03)";
    });
    pill.addEventListener("mouseleave", () => {
      pill.style.opacity = "0.94";
      pill.style.transform = "scale(1)";
    });

    pill.addEventListener(
      "click",
      (ev) => {
        ev.preventDefault();
        ev.stopPropagation();
        chrome.runtime.sendMessage({
          type: "KESTREL_GRAB_VIDEO",
          targetUrl: pickBestUrl(video),
          pageUrl: location.href,
          title: document.title || ""
        });
      },
      true
    );

    document.documentElement.appendChild(pill);
    tracked.push({ video, pill });
  }

  function syncAll() {
    document.querySelectorAll("video").forEach(attachIdmBar);
    for (let i = tracked.length - 1; i >= 0; i--) {
      const { video, pill } = tracked[i];
      if (!document.contains(video)) {
        pill.remove();
        tracked.splice(i, 1);
        continue;
      }
      const r = video.getBoundingClientRect();
      if (r.width >= 180 && r.height >= 100 && r.bottom > 40 && r.top < window.innerHeight - 40) {
        pill.style.display = "inline-flex";
        pill.style.top = `${Math.max(8, r.top + 10)}px`;
        pill.style.right = `${Math.max(8, window.innerWidth - r.right + 10)}px`;
      } else {
        pill.style.display = "none";
      }
    }
  }

  setInterval(syncAll, 700);
  window.addEventListener("scroll", syncAll, { passive: true });
  window.addEventListener("resize", syncAll, { passive: true });
  syncAll();
})();
