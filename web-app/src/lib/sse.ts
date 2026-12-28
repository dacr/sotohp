// Live-update bus: a single SSE connection to GET /api/system/events (see EventBusService /
// eventsEndpoint in ApiApp.scala) tells every connected client about mutations as they happen.
//
// Native EventSource can't set an Authorization header, so the token travels as a `?token=`
// query param — the backend already accepts that as a fallback (SecureEndpoints.bearerAuth).
// EventSource auto-reconnects on its own, but always to the exact URL it was constructed with —
// so a stale token would never get refreshed. We instead close and reopen by hand on every
// `error`, rebuilding the URL (and its token) from scratch each time.

export type ApiEventAction = "created" | "updated" | "deleted";

export interface ApiEvent {
  entity: string;
  id?: string | null;
  action: ApiEventAction;
}

const RECONNECT_DELAY_MS = 3000;
/** A page out of sight for that long stops listening. */
const HIDDEN_DELAY_MS = 60_000;

/** A proxy cuts an idle connection every minute or so : back at once, nothing is worth reading again. */
const MISSED_AFTER_MS = 10_000;

/** `onMissed` : listening again after a while, anything may have changed meanwhile. */
export function connectEvents(getToken: () => string | null | undefined, onEvent: (event: ApiEvent) => void, onMissed: () => void): () => void {
  let es: EventSource | null = null;
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let hiddenTimer: ReturnType<typeof setTimeout> | null = null;
  let stopped = false;
  let lostAt: number | null = null;

  function open() {
    if (reconnectTimer) clearTimeout(reconnectTimer);
    reconnectTimer = null;
    if (stopped || es) return;
    const token = getToken();
    const url = token ? `/api/system/events?token=${encodeURIComponent(token)}` : "/api/system/events";
    es = new EventSource(url);
    es.onopen = () => {
      if (lostAt !== null && Date.now() - lostAt > MISSED_AFTER_MS) onMissed();
      lostAt = null;
    };
    es.onmessage = (ev) => {
      try {
        // the server writes the action as {"type":"updated"}
        const { action, ...event } = JSON.parse(ev.data) as Omit<ApiEvent, "action"> & { action: ApiEventAction | { type: ApiEventAction } };
        onEvent({ ...event, action: typeof action === "string" ? action : action.type });
      } catch {
        /* malformed frame, ignore */
      }
    };
    es.onerror = () => {
      es?.close();
      es = null;
      lostAt ??= Date.now();
      if (!stopped) reconnectTimer = setTimeout(open, RECONNECT_DELAY_MS);
    };
  }

  function close() {
    if (reconnectTimer) clearTimeout(reconnectTimer);
    if (hiddenTimer) clearTimeout(hiddenTimer);
    reconnectTimer = hiddenTimer = null;
    if (es) lostAt ??= Date.now();
    es?.close();
    es = null;
  }

  // a page left behind (the browser keeps it whole for the back button) or a tab out of sight would hold one of the few
  // connections a browser opens to a server, and the radio of a phone
  function onVisibility() {
    if (document.visibilityState === "hidden") hiddenTimer ??= setTimeout(close, HIDDEN_DELAY_MS);
    else {
      if (hiddenTimer) clearTimeout(hiddenTimer);
      hiddenTimer = null;
      open();
    }
  }
  window.addEventListener("pagehide", close);
  window.addEventListener("pageshow", open);
  document.addEventListener("visibilitychange", onVisibility);
  open();

  return () => {
    stopped = true;
    close();
    window.removeEventListener("pagehide", close);
    window.removeEventListener("pageshow", open);
    document.removeEventListener("visibilitychange", onVisibility);
  };
}
