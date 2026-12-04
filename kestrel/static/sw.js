"use strict";

/* Minimal service worker so Chrome / Android treats Kestrel as a full
   installable PWA and supports Web Share Target. API and WebSocket traffic
   always go straight to the live local server. */

const CACHE = "kestrel-shell-v1";
const SHELL = ["/", "/manifest.webmanifest", "/icon-192.png", "/icon-512.png", "/icon-maskable.png"];

self.addEventListener("install", event => {
  event.waitUntil(
    caches.open(CACHE).then(cache => cache.addAll(SHELL)).catch(() => null)
  );
  self.skipWaiting();
});

self.addEventListener("activate", event => {
  event.waitUntil(
    caches.keys().then(keys =>
      Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k)))
    )
  );
  self.clients.claim();
});

self.addEventListener("fetch", event => {
  const { request } = event;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.pathname.startsWith("/api/") || url.pathname === "/ws") return;
  event.respondWith(
    fetch(request)
      .then(response => {
        if (response.ok && SHELL.includes(url.pathname)) {
          const clone = response.clone();
          caches.open(CACHE).then(cache => cache.put(request, clone)).catch(() => null);
        }
        return response;
      })
      .catch(() => caches.match(request))
  );
});
