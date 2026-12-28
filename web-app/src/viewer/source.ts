// What the photo viewer goes through : the whole timeline, or the list it was opened from (search results, a cluster,
// a person's photos...). Kept out of the address : a photo opened from a link goes through the timeline.
import { flushSync } from "react-dom";
import type { Media } from "../lib/api-client";
import { currentRoute, navigate } from "../lib/router";

export interface ViewerItem {
  accessKey?: string;
  /** when only the original is known (faces, portfolios), its access key is asked for when it is shown */
  originalId?: string;
  media?: Media;
}

export type ViewerSource = { kind: "timeline"; index: number } | { kind: "list"; id: string; items: ViewerItem[]; index: number };

let source: ViewerSource | null = null;
/** the size of the image the viewer opens from : its place is known before anything is loaded */
export let openedSize: { accessKey: string; width: number; height: number } | null = null;

export const viewerSource = () => source;
export const setViewerSource = (next: ViewerSource) => (source = next);

const reveals = new Set<(id: string, index: number) => void>();

/** The grids bring the photo shown by the viewer in sight : it is there once the viewer is closed. */
export function onReveal(listener: (id: string, index: number) => void): () => void {
  reveals.add(listener);
  return () => reveals.delete(listener);
}

export function reveal() {
  if (source) reveals.forEach((listener) => listener(source!.kind === "timeline" ? "timeline" : source!.id, source!.index));
}

const calm = () => window.matchMedia("(prefers-reduced-motion: reduce)").matches;

/**
 * During the movement the browser gives every touch to the root of the page. Nobody waits for an animation : a touch
 * ends it, and goes to what is under the finger, a button to tap or the photo to swipe.
 */
function yieldToTouches(transition: ViewTransition) {
  const root = document.documentElement;
  const down = new Set<number>();
  const onDown = (event: PointerEvent) => {
    if (event.target !== root) return;
    down.add(event.pointerId);
    transition.skipTransition();
    void transition.finished.catch(() => {}).then(() => {
      if (down.has(event.pointerId)) document.elementFromPoint(event.clientX, event.clientY)?.dispatchEvent(new PointerEvent("pointerdown", event));
    });
  };
  const onEnd = (event: PointerEvent) => void down.delete(event.pointerId);
  const onClick = (event: MouseEvent) => {
    if (event.target !== root) return;
    transition.skipTransition();
    void transition.finished.catch(() => {}).then(() => document.elementFromPoint(event.clientX, event.clientY)?.closest<HTMLElement>("button, a")?.click());
  };
  window.addEventListener("pointerdown", onDown, true);
  window.addEventListener("pointerup", onEnd, true);
  window.addEventListener("pointercancel", onEnd, true);
  window.addEventListener("click", onClick, true);
  const stop = () => {
    window.removeEventListener("pointerdown", onDown, true);
    window.removeEventListener("pointerup", onEnd, true);
    window.removeEventListener("pointercancel", onEnd, true);
    window.removeEventListener("click", onClick, true);
  };
  // the click of a touch that ended the movement comes once the finger is lifted
  void transition.finished.catch(() => {}).then(() => {
    const wait = () => (down.size > 0 ? setTimeout(wait, 100) : setTimeout(stop, 100));
    wait();
  });
}

/** Opens the viewer, the tile growing into the photo where the browser knows how to. */
export function openPhoto(next: ViewerSource, accessKey: string, tile?: HTMLElement | null) {
  source = next;
  const image = tile?.querySelector<HTMLImageElement>("img");
  openedSize = image?.naturalWidth ? { accessKey, width: image.naturalWidth, height: image.naturalHeight } : null;
  const go = () => navigate(`/photo/${accessKey}`);
  if (!image || !document.startViewTransition || calm()) return go();
  image.style.viewTransitionName = "photo";
  const transition = document.startViewTransition(() => {
    image.style.viewTransitionName = "";
    flushSync(go);
  });
  yieldToTouches(transition);
}

/** Closes the viewer with the same movement, back to the tile when it is in sight. */
export function closePhoto(leave: () => void) {
  if (!document.startViewTransition || calm()) return leave();
  const before = currentRoute().url;
  const transition = document.startViewTransition(async () => {
    leave();
    const deadline = performance.now() + 400;
    while (currentRoute().url === before && performance.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 8));
    await new Promise((resolve) => setTimeout(resolve, 16));
    const image = source ? document.querySelector<HTMLElement>(`.screen [data-index="${source.index}"] img`) : null;
    const box = image?.getBoundingClientRect();
    if (image && box && box.bottom > 0 && box.top < window.innerHeight) {
      image.style.viewTransitionName = "photo";
      setTimeout(() => (image.style.viewTransitionName = ""), 400);
    }
  });
  yieldToTouches(transition);
}
