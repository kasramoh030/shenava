/* Nava service worker — network-first for app shell & API, cache as offline fallback */
const CACHE = 'nava-v55';
const MEDIA_CACHE = 'nava-media-v1'; // images: download once, serve from cache
const SHELL = ['/', '/index.html', '/styles.css?v=55', '/app.js?v=55', '/i18n.js?v=55', '/manifest.webmanifest', '/icons/icon.svg', '/icons/icon-192.png', '/icons/icon-512.png', '/icons/icon-512-maskable.png', '/fonts/vazirmatn-arabic.woff2', '/fonts/vazirmatn-latin.woff2', '/fonts/inter-latin-400.woff2', '/fonts/inter-latin-600.woff2', '/fonts/inter-latin-700.woff2', '/fonts/inter-latin-800.woff2'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((keys) => Promise.all(keys.filter((k) => k !== CACHE && k !== MEDIA_CACHE).map((k) => caches.delete(k)))).then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET') return;
  // Audio streams (offline downloads) must never be intercepted/cached here —
  // the app stores downloaded episodes as Blobs in IndexedDB instead.
  if (url.pathname.startsWith('/api/audio')) return;
  // Images (artwork wherever it is hosted): cache-first in the media cache,
  // so each image downloads once and foreground data is not spent repeatedly.
  const isImage = e.request.destination === 'image' || /\.(jpe?g|png|webp|gif|svg|avif)(\?|$)/i.test(url.pathname);
  if (isImage) {
    e.respondWith((async () => {
      const cache = await caches.open(MEDIA_CACHE);
      const hit = await cache.match(e.request);
      if (hit) return hit;
      try {
        const res = await fetch(e.request);
        if (res && (res.status === 200 || res.type === 'opaque')) {
          cache.put(e.request, res.clone()).catch(() => {});
        }
        return res;
      } catch (err) {
        return hit || Response.error();
      }
    })());
    return;
  }
  // Network-first for everything same-origin (API + app shell + static):
  // deploys are visible immediately; cache is only an offline fallback.
  e.respondWith(
    fetch(e.request).then((res) => {
      if (res && res.status === 200 && url.origin === location.origin) {
        const copy = res.clone();
        caches.open(CACHE).then((c) => c.put(e.request, copy));
      }
      return res;
    }).catch(() => caches.match(e.request))
  );
});
