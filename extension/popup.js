const DEFAULT_SERVER = "http://127.0.0.1:8777";
const srvInput = document.getElementById("srv");

chrome.storage.local.get({ kestrelServer: DEFAULT_SERVER }, (items) => {
  srvInput.value = items.kestrelServer || DEFAULT_SERVER;
});

srvInput.addEventListener("change", () => {
  chrome.storage.local.set({ kestrelServer: srvInput.value.trim() || DEFAULT_SERVER });
});

document.getElementById("grabPage").addEventListener("click", () => {
  chrome.tabs.query({ active: true, currentWindow: true }, (tabs) => {
    const tab = tabs && tabs[0];
    if (!tab || !tab.url) return;
    chrome.runtime.sendMessage({
      type: "KESTREL_GRAB_VIDEO",
      targetUrl: tab.url,
      pageUrl: tab.url,
      title: tab.title || ""
    });
    window.close();
  });
});
