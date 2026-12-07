/* Control Parental - app del padre (PWA)
 * Cachea solo la interfaz. Los datos siempre vienen de Supabase.
 */
const CACHE = "cp-parent-v20";
const SHELL = [
  "./",
  "./index.html",
  "./pc.html",
  "./style.css",
  "./app.js",
  "./config.js",
  "./manifest.json",
  "./icon-192.png",
  "./icon-512.png",
  "./icon-maskable-512.png"
];

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE)
      .then((cache) => cache.addAll(SHELL))
      .then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(
        keys.filter((key) => key !== CACHE).map((key) => caches.delete(key))
      ))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const request = event.request;
  if (request.method !== "GET") return;

  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;

  // Navegacion: red primero, cache como respaldo sin conexion.
  if (request.mode === "navigate") {
    event.respondWith(
      fetch(request)
        .then((response) => {
          const copy = response.clone();
          caches.open(CACHE).then((cache) => cache.put("./index.html", copy));
          return response;
        })
        .catch(() => caches.match("./index.html"))
    );
    return;
  }

  // Descargas grandes (instalador de PC): nunca se guardan en la cache.
  const isDownload = /\.(zip|exe)$/i.test(url.pathname);

  // Estaticos: red primero para no quedarse con una version vieja del panel;
  // si no hay internet, se usa la copia guardada.
  event.respondWith(
    fetch(request)
      .then((response) => {
        if (response && response.ok && !isDownload) {
          const copy = response.clone();
          caches.open(CACHE).then((cache) => cache.put(request, copy));
        }
        return response;
      })
      .catch(() => caches.match(request))
  );
});
