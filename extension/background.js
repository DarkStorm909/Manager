// Kestrel IDM Video Grabber — Background Service Worker
// Opens Kestrel's Confirm Download modal (8K/4K/MP3/Directory) in a compact window or active Kestrel tab!

const DEFAULT_SERVER = "http://127.0.0.1:8777";

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (!msg || msg.type !== "KESTREL_GRAB_VIDEO") return false;

  chrome.storage.local.get({ kestrelServer: DEFAULT_SERVER }, (items) => {
    const base = (items.kestrelServer || DEFAULT_SERVER).replace(/\/+$/, "");
    const targetUrl = msg.targetUrl || msg.pageUrl;
    const confirmUrl = `${base}/?shared=${encodeURIComponent(targetUrl)}&auto=1`;

    chrome.windows.create(
      {
        url: confirmUrl,
        type: "popup",
        width: 560,
        height: 680,
        focused: true
      },
      () => sendResponse({ ok: true })
    );
  });
  return true;
});
