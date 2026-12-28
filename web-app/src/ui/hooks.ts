import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore, type RefObject } from "react";

/** The current time, renewed every `period` milliseconds. */
export function useNow(period: number): number {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), period);
    return () => clearInterval(timer);
  }, [period]);
  return now;
}

export function useMediaQuery(query: string): boolean {
  return useSyncExternalStore(
    (listener) => {
      const list = window.matchMedia(query);
      list.addEventListener("change", listener);
      return () => list.removeEventListener("change", listener);
    },
    () => window.matchMedia(query).matches
  );
}

/** A phone held upright, or a narrow window. */
export const useNarrow = () => useMediaQuery("(max-width: 699px)");

/** A phone held sideways. */
export const useShort = () => useMediaQuery("(max-height: 480px)");

/** The width of an element and its distance to the top of the page, measured before the first paint. */
export function useMeasure(ref: RefObject<HTMLElement | null>): { width: number; top: number } {
  const [box, setBox] = useState({ width: 0, top: 0 });
  useLayoutEffect(() => {
    const element = ref.current;
    if (!element) return;
    const measure = () => {
      const rect = element.getBoundingClientRect();
      const next = { width: Math.round(rect.width), top: Math.round(rect.top + window.scrollY) };
      setBox((old) => (old.width === next.width && old.top === next.top ? old : next));
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    observer.observe(document.body);
    return () => observer.disconnect();
  }, [ref]);
  return box;
}

/** The part of the page in sight, renewed as it scrolls ; `moving` until it stands still. */
export function useViewport(): { top: number; height: number; moving: boolean } {
  const [view, setView] = useState(() => ({ top: window.scrollY, height: window.innerHeight, moving: false }));
  useEffect(() => {
    let frame = 0;
    let rest: ReturnType<typeof setTimeout> | undefined;
    const update = (moving: boolean) => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => setView({ top: window.scrollY, height: window.innerHeight, moving }));
    };
    const onMove = () => {
      update(true);
      clearTimeout(rest);
      rest = setTimeout(() => update(false), 140);
    };
    window.addEventListener("scroll", onMove, { passive: true });
    window.addEventListener("resize", onMove);
    return () => {
      cancelAnimationFrame(frame);
      clearTimeout(rest);
      window.removeEventListener("scroll", onMove);
      window.removeEventListener("resize", onMove);
    };
  }, []);
  return view;
}

/**
 * The same item stays under the eyes when the tiles change size or the window turns. `layout` : renewed with the places
 * of the items ; `at` : the item at a height of the page ; `topOf` : where an item is, in the page.
 */
export function useKeptPlace(layout: unknown, view: { top: number; height: number }, at: (y: number) => number | null, topOf: (item: number) => number, moved: (item: number) => number = (item) => item) {
  const anchor = useRef<{ item: number; dy: number } | null>(null);
  const known = useRef({ layout, window: window.innerWidth });
  useLayoutEffect(() => {
    if (known.current.layout === layout) return;
    known.current = { layout, window: window.innerWidth };
    // a screen on its way to where it was left goes on
    if (!anchor.current || restoring) return;
    window.scrollTo(0, topOf(moved(anchor.current.item)) - anchor.current.dy);
  }, [layout]);
  useEffect(() => {
    // the window was just turned : what it shows for now says nothing of what was looked at
    if (Math.abs(window.innerWidth - known.current.window) > 40) return;
    const top = window.scrollY;
    const item = top < 40 ? null : at(top + view.height * 0.3);
    anchor.current = item === null ? null : { item, dy: topOf(item) - top };
  }, [layout, view]);
  return anchor;
}

// kept with the tab : a phone drops the pages left in the background and loads them again when they are shown
const SCROLLS = "app.scrolls";
const scrolls = new Map<string, number>(readScrolls());

function readScrolls(): [string, number][] {
  try {
    const kept = JSON.parse(sessionStorage.getItem(SCROLLS) ?? "[]");
    return Array.isArray(kept) ? kept : [];
  } catch {
    return [];
  }
}

function keepScrolls() {
  try {
    sessionStorage.setItem(SCROLLS, JSON.stringify([...scrolls].slice(-60)));
  } catch {
    // private browsing or a full storage : the screens open at their top after a reload
  }
}
window.addEventListener("pagehide", keepScrolls);
document.addEventListener("visibilitychange", () => document.visibilityState === "hidden" && keepScrolls());

let restoring = false;
/** Something else decided where the page goes. */
export function stopRestoringScroll() {
  restoring = false;
}

/** Finds a screen at the height it was left, once it is tall enough again. */
export function useScrollMemory(url: string) {
  useLayoutEffect(() => {
    const goal = scrolls.get(url) ?? 0;
    restoring = true;
    const deadline = performance.now() + 10000;
    let frame = 0;
    const restore = () => {
      if (!restoring) return;
      const reachable = document.documentElement.scrollHeight - window.innerHeight >= goal;
      window.scrollTo(0, goal);
      if (!reachable && performance.now() < deadline) frame = requestAnimationFrame(restore);
      else restoring = false;
    };
    restore();
    const onScroll = () => {
      if (!restoring) scrolls.set(url, window.scrollY);
    };
    // the user scrolls while the content still comes : they decide
    window.addEventListener("scroll", onScroll, { passive: true });
    window.addEventListener("touchmove", stopRestoringScroll, { passive: true });
    window.addEventListener("wheel", stopRestoringScroll, { passive: true });
    return () => {
      cancelAnimationFrame(frame);
      window.removeEventListener("scroll", onScroll);
      window.removeEventListener("touchmove", stopRestoringScroll);
      window.removeEventListener("wheel", stopRestoringScroll);
    };
  }, [url]);
}

export function forgetScroll(url: string) {
  scrolls.delete(url);
}

/** Runs a keyboard shortcut unless something is being typed or a dialog is open. */
export function useKeys(active: boolean, onKey: (event: KeyboardEvent) => void) {
  const latest = useRef(onKey);
  latest.current = onKey;
  useEffect(() => {
    if (!active) return;
    const listener = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      if (event.defaultPrevented || target?.closest?.("input, textarea, select, [contenteditable]") || document.querySelector("dialog[open]")) return;
      latest.current(event);
    };
    window.addEventListener("keydown", listener);
    return () => window.removeEventListener("keydown", listener);
  }, [active]);
}
