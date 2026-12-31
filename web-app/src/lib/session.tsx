// Who is using the app and how it talks to the server. Without authentication (the home network) it starts at once ;
// with Keycloak the app only shows once signed in, its service worker already holding the token : the images are plain
// <img> requests, the service worker adds the Authorization header to them so that the token never is in an address.
import Keycloak from "keycloak-js";
import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { ApiClient } from "./api-client";
import { TimelineStore } from "./timeline-store";

export interface Session {
  api: ApiClient;
  timeline: TimelineStore;
  authEnabled: boolean;
  username: string;
  logout: () => void;
  getToken: () => string | null | undefined;
}

const SessionContext = createContext<Session | null>(null);

export function useSession(): Session {
  const session = useContext(SessionContext);
  if (!session) throw new Error("useSession() must be used within <SessionProvider>");
  return session;
}

export const useApi = () => useSession().api;
export const useTimelineStore = () => useSession().timeline;

function pushToken(worker: ServiceWorker | null | undefined, token: string | null | undefined) {
  if (worker && token) worker.postMessage({ type: "SET_TOKEN", token });
}

async function registerWorker(getToken: () => string | undefined, authEnabled: boolean) {
  if (!("serviceWorker" in navigator) || import.meta.env.DEV) return;
  const container = navigator.serviceWorker;
  container.addEventListener("controllerchange", () => pushToken(container.controller, getToken()));
  container.addEventListener("message", (event) => {
    if (event.data?.type === "REQUEST_TOKEN") pushToken(event.source as ServiceWorker, getToken());
  });
  try {
    // left by the app when it was under /app
    for (const former of await container.getRegistrations()) if (new URL(former.scope).pathname === "/app/") await former.unregister();
    await container.register("/service-worker.js" + (authEnabled ? "?auth=1" : ""), { scope: "/" });
    if (!authEnabled) return;
    // the first images must already carry the token : wait for the worker to control this page, but not forever
    const deadline = Date.now() + 2000;
    while (!container.controller && Date.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 25));
    pushToken(container.controller, getToken());
  } catch (error) {
    console.warn("[sotohp] no service worker, the app only works online", error);
  }
}

async function start(setError: (message: string) => void): Promise<Session | null> {
  const config = await fetch("/api/system/config")
    .then((response) => (response.ok ? response.json() : null))
    .catch(() => null);
  const auth = config?.auth as { enabled: boolean; url: string; realm: string; clientId: string } | undefined;

  if (!auth?.enabled) {
    void registerWorker(() => undefined, false);
    const api = new ApiClient("", { getToken: () => null });
    return { api, timeline: new TimelineStore(api), authEnabled: false, username: "", logout: () => {}, getToken: () => null };
  }

  const keycloak = new Keycloak({ url: auth.url, realm: auth.realm, clientId: auth.clientId });
  const redirectUri = window.location.href;
  const authenticated = await keycloak.init({
    onLoad: "check-sso",
    silentCheckSsoRedirectUri: window.location.origin + "/silent-check-sso.html",
    checkLoginIframe: false,
    responseMode: "query",
    redirectUri,
  });
  const url = new URL(window.location.href);
  if (!authenticated) {
    if (url.searchParams.has("code")) setError("The sign in answer was received but your session could not be validated.");
    else await keycloak.login({ redirectUri });
    return null;
  }
  if (url.searchParams.has("code")) {
    ["code", "state", "session_state", "iss"].forEach((name) => url.searchParams.delete(name));
    window.history.replaceState(window.history.state, "", url.toString());
  }
  const getToken = () => keycloak.token;
  await registerWorker(getToken, true);
  const api = new ApiClient("", {
    getToken,
    refreshToken: () => keycloak.updateToken(30),
    onToken: (token) => pushToken(navigator.serviceWorker?.controller, token),
  });
  return {
    api,
    timeline: new TimelineStore(api),
    authEnabled: true,
    username: keycloak.tokenParsed?.preferred_username || "",
    logout: () => void keycloak.logout({ redirectUri: window.location.origin + "/" }),
    getToken,
  };
}

export function SessionProvider({ children }: { children: ReactNode }) {
  const [session, setSession] = useState<Session | null>(null);
  const [error, setError] = useState<string | null>(null);
  const started = useRef(false);

  useEffect(() => {
    if (started.current) return;
    started.current = true;
    start(setError)
      .then((next) => next && setSession(next))
      .catch((reason) => setError(reason instanceof Error ? reason.message : "The sign in server does not answer."));
  }, []);

  if (error)
    return (
      <main className="fatal">
        <h1>Sign in failed</h1>
        <p>{error}</p>
        <button className="button primary" onClick={() => window.location.reload()}>
          Try again
        </button>
      </main>
    );
  if (!session) return null;
  return <SessionContext.Provider value={session}>{children}</SessionContext.Provider>;
}
