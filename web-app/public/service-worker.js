// The service worker of the web app, for every page of the site but the ones of the others (OTHERS).
//  - the shell of the app (its page and its hashed assets) is kept, so that it opens at once and tells what happens
//    when the server cannot be reached ;
//  - with authentication, the bearer token is added to the image requests, which cannot carry it by themselves.
// The photos themselves are never stored here : the browser's own cache has them, for as long as the server says.
const SHELL = "sotohp-shell-2";
const PAGE = "/";
// the classic interface, the API and its documentation, the former address of the web app (the server redirects it)
const OTHERS = /^\/(old|api|docs|app)(\/|$)/;

// registered as service-worker.js?auth=1 when an authentication is needed : known again each time the browser starts it
const AUTH = new URL(self.location.href).searchParams.has("auth");
let authToken = null;

self.addEventListener("install", (event) => {
  self.skipWaiting();
  event.waitUntil(caches.open(SHELL).then((cache) => cache.add(PAGE)).catch(() => {}));
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    (async () => {
      for (const name of await caches.keys()) if (name.startsWith("sotohp-shell-") && name !== SHELL) await caches.delete(name);
      await self.clients.claim();
      await requestToken();
    })()
  );
});

self.addEventListener("message", (event) => {
  if (event.data?.type === "SET_TOKEN") authToken = event.data.token;
});

async function requestToken() {
  for (const client of await self.clients.matchAll({ includeUncontrolled: true })) client.postMessage({ type: "REQUEST_TOKEN" });
}

const isImage = (path) => /^\/api\/(media|face)\/[^/]+\/content(\/|$)/.test(path) || /^\/api\/portfolio\/asset\/[^/]+\/thumbnail$/.test(path);

async function image(request) {
  // no token : this worker was just started again by the browser, the page gives it
  if (!authToken) {
    await requestToken();
    const deadline = Date.now() + 1000;
    while (!authToken && Date.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 25));
  }
  if (!authToken) return fetch(request);
  // a fresh request : the "no-cors" mode of an <img> would drop the Authorization header
  return fetch(request.url, { headers: { Authorization: `Bearer ${authToken}` }, credentials: "same-origin", cache: request.cache, signal: request.signal });
}

// a new build comes with new assets : the ones of the previous build are of no use any more
async function keepPage(response) {
  const cache = await caches.open(SHELL);
  const [before, now] = await Promise.all([cache.match(PAGE).then((kept) => kept?.text()), response.clone().text()]);
  if (before === now) return;
  if (before) for (const request of await cache.keys()) if (new URL(request.url).pathname.startsWith("/assets/")) await cache.delete(request);
  await cache.put(PAGE, response);
}

async function page(request) {
  try {
    const response = await fetch(request);
    if (response.ok) await keepPage(response.clone());
    return response;
  } catch (error) {
    const kept = await caches.match(PAGE);
    if (kept) return kept;
    throw error;
  }
}

async function asset(request) {
  const kept = await caches.match(request);
  if (kept) return kept;
  const response = await fetch(request);
  if (response.ok) {
    const cache = await caches.open(SHELL);
    cache.put(request, response.clone());
  }
  return response;
}

self.addEventListener("fetch", (event) => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== self.location.origin) return;
  if (AUTH && isImage(url.pathname)) event.respondWith(image(event.request));
  else if (event.request.mode === "navigate" && !OTHERS.test(url.pathname)) event.respondWith(page(event.request));
  else if (url.pathname.startsWith("/assets/")) event.respondWith(asset(event.request));
});
