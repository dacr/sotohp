// Where the Scala API serves this interface, the web app (web-app/) has the root. Next.js adds it to its own links and
// routes (next.config.ts) ; what it does not handle (plain <a>, <img>, the service worker) has to add it by itself.
export const BASE_PATH = "/old";
