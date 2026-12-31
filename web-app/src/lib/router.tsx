// The router : paths, and overlays (sheets, dialogs, the photo viewer's panels) that the back button or
// gesture of a phone closes, as a native application does, instead of leaving the screen behind them.
import { createContext, useContext, useEffect, useRef, useSyncExternalStore, type AnchorHTMLAttributes, type MouseEvent } from "react";
import { fromClassic } from "./classic-links";

export interface Route {
  /** without a trailing slash : "/", "/bags", "/photo/<key>" */
  path: string;
  query: URLSearchParams;
  /** path and query, what identifies the screen */
  url: string;
}

interface HistoryState {
  /** how many overlays are open at this entry of the history */
  overlays?: number;
  /** this entry was reached from inside the app : closing it goes back, instead of opening the parent screen */
  inside?: boolean;
}

function parse(): Route {
  const path = window.location.pathname.replace(/\/+$/, "") || "/";
  return { path, query: new URLSearchParams(window.location.search), url: path + window.location.search };
}

// a bookmark of the classic interface, from the time it was at the root
const moved = fromClassic(window.location.pathname, new URLSearchParams(window.location.search));
if (moved) window.history.replaceState(window.history.state, "", moved);

let current = parse();
const listeners = new Set<() => void>();
const overlays: (() => void)[] = [];
let pendingBacks = 0;
let afterBacks: (() => void)[] = [];

function historyState(): HistoryState {
  return (window.history.state as HistoryState | null) ?? {};
}

function refresh() {
  const next = parse();
  if (next.url === current.url) return;
  current = next;
  listeners.forEach((listener) => listener());
}

window.addEventListener("popstate", () => {
  if (pendingBacks > 0 && --pendingBacks === 0) {
    const waiting = afterBacks;
    afterBacks = [];
    refresh();
    waiting.forEach((run) => run());
    return;
  }
  // the overlays above this entry of the history were left by the back button
  const expected = historyState().overlays ?? 0;
  while (overlays.length > expected) overlays.pop()!();
  refresh();
});

/** history.back() only takes effect later : what follows it must wait, or it would be undone by it. */
function afterPendingBacks(run: () => void) {
  if (pendingBacks > 0) afterBacks.push(run);
  else run();
}

/** Another photo in the viewer : the address follows, what is open stays open and the history does not grow. */
export function replacePath(to: string) {
  afterPendingBacks(() => {
    window.history.replaceState(window.history.state, "", to);
    refresh();
  });
}

export function navigate(to: string, options: { replace?: boolean } = {}) {
  // overlays left open would be closed by the next back : closed now, the history entry of the first one reused
  const open = overlays.splice(0);
  open.reverse().forEach((close) => close());
  if (open.length > 1) {
    pendingBacks++;
    window.history.go(1 - open.length);
  }
  afterPendingBacks(() => {
    const replace = options.replace || open.length > 0;
    const state: HistoryState = { inside: replace ? historyState().inside || open.length > 0 : true };
    window.history[replace ? "replaceState" : "pushState"](state, "", to);
    refresh();
  });
}

/** Closes a screen shown over another one : back to where it was opened from, or to `parent` for a direct link. */
export function leave(parent: string) {
  afterPendingBacks(() => {
    if (historyState().inside) window.history.back();
    else navigate(parent, { replace: true });
  });
}

/** Declares an open overlay ; the function returned closes its history entry, to call when it closes by itself. */
export function openOverlay(close: () => void): () => void {
  let open = true;
  const entry = () => {
    open = false;
    close();
  };
  afterPendingBacks(() => {
    if (!open) return;
    overlays.push(entry);
    window.history.pushState({ ...historyState(), overlays: overlays.length } satisfies HistoryState, "");
  });
  return () => {
    if (!open) return;
    open = false;
    const index = overlays.indexOf(entry);
    if (index < 0) return;
    overlays.splice(index, 1);
    pendingBacks++;
    window.history.back();
  };
}

/** The back button closes what is shown while `active`. */
export function useBackToClose(active: boolean, onClose: () => void) {
  const latest = useRef(onClose);
  latest.current = onClose;
  useEffect(() => {
    if (!active) return;
    return openOverlay(() => latest.current());
  }, [active]);
}

/** The address of the screen kept behind an open photo : it goes on showing what it showed. */
export const ScreenRoute = createContext<Route | null>(null);

/** The address a screen answers to. */
export function useRoute(): Route {
  const live = useLiveRoute();
  return useContext(ScreenRoute) ?? live;
}

/** What the address bar says. */
export function useLiveRoute(): Route {
  return useSyncExternalStore(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => current
  );
}

export function currentRoute(): Route {
  return current;
}

/** Changes the query of the current screen, without a new entry in the history. */
export function replaceQuery(changes: Record<string, string | undefined>) {
  const query = new URLSearchParams(current.query);
  for (const [name, value] of Object.entries(changes)) {
    if (value) query.set(name, value);
    else query.delete(name);
  }
  const text = query.toString();
  afterPendingBacks(() => {
    window.history.replaceState(window.history.state, "", current.path + (text ? `?${text}` : ""));
    refresh();
  });
}

export function isPlainClick(event: MouseEvent): boolean {
  return event.button === 0 && !event.metaKey && !event.ctrlKey && !event.shiftKey && !event.altKey;
}

export function Link({ to, onClick, ...rest }: { to: string } & Omit<AnchorHTMLAttributes<HTMLAnchorElement>, "href">) {
  return (
    <a
      {...rest}
      href={to}
      onClick={(event) => {
        onClick?.(event);
        if (event.defaultPrevented || !isPlainClick(event)) return;
        event.preventDefault();
        navigate(to);
      }}
    />
  );
}
