// Selecting tiles : a long press then a slide of the finger on a touch screen, the round box of a tile, Shift+click or
// a drag with a mouse. Works on any grid whose tiles carry their place in `data-index`.
import { useCallback, useEffect, useMemo, useRef, useState, type RefObject } from "react";
import { isPlainClick, useBackToClose } from "../lib/router";

export interface Selection {
  /** the keys of the selected items */
  keys: ReadonlySet<string>;
  active: boolean;
  clear: () => void;
  set: (keys: Iterable<string>) => void;
  toggle: (index: number) => void;
}

interface Options {
  keyAt: (index: number) => string | undefined;
  /** opens a tile, when nothing is being selected */
  onOpen: (index: number, tile: HTMLElement) => void;
  /** for the screens made to select : a click selects from the start */
  always?: boolean;
  enabled?: boolean;
  initial?: Iterable<string>;
}

const LONG_PRESS = 380;
const EDGE = 90;

const tileOf = (target: EventTarget | null) => (target as Element | null)?.closest?.<HTMLElement>("[data-index]") ?? null;
const indexOf = (tile: HTMLElement | null) => (tile ? Number(tile.dataset.index) : -1);

export function useSelection(container: RefObject<HTMLElement | null>, options: Options): Selection {
  const [keys, setKeys] = useState<ReadonlySet<string>>(() => new Set(options.initial));
  const current = useRef({ keys, options });
  current.current = { keys, options };
  // the selection before the slide in progress, and where it started from
  const slide = useRef<{ from: number; base: ReadonlySet<string>; adding: boolean } | null>(null);
  const lastIndex = useRef<number | null>(null);

  const clear = useCallback(() => setKeys(new Set()), []);

  const cover = useCallback((to: number) => {
    const { from, base, adding } = slide.current!;
    const next = new Set(base);
    for (let i = Math.min(from, to); i <= Math.max(from, to); i++) {
      const key = current.current.options.keyAt(i);
      if (key === undefined) continue;
      if (adding) next.add(key);
      else next.delete(key);
    }
    lastIndex.current = to;
    setKeys(next);
  }, []);

  const toggle = useCallback((index: number) => {
    const key = current.current.options.keyAt(index);
    if (key === undefined) return;
    lastIndex.current = index;
    setKeys((old) => {
      const next = new Set(old);
      if (!next.delete(key)) next.add(key);
      return next;
    });
  }, []);

  const enabled = options.enabled !== false;
  useEffect(() => {
    const element = container.current;
    if (!element) return;

    let press: ReturnType<typeof setTimeout> | undefined;
    let start = { x: 0, y: 0 };
    let point = { x: 0, y: 0 };
    let sliding = false;
    let ignoreClick = false;
    let touchedAt = -Infinity;
    let frame = 0;

    const begin = (index: number) => {
      const { keys: base, options: now } = current.current;
      const key = now.keyAt(index);
      if (key === undefined) return;
      slide.current = { from: index, base, adding: !base.has(key) };
      sliding = true;
      ignoreClick = true;
      cover(index);
      frame = requestAnimationFrame(follow);
    };
    // the page follows a finger held near its top or its bottom
    const follow = () => {
      if (!sliding) return;
      const above = EDGE + 40 - point.y;
      const below = point.y - (window.innerHeight - EDGE);
      const speed = above > 0 ? -above / 6 : below > 0 ? below / 6 : 0;
      if (speed) window.scrollBy(0, speed);
      const index = indexOf(tileOf(document.elementFromPoint(point.x, point.y)));
      if (index >= 0 && index !== lastIndex.current) cover(index);
      frame = requestAnimationFrame(follow);
    };
    const end = () => {
      clearTimeout(press);
      cancelAnimationFrame(frame);
      sliding = false;
      slide.current = null;
    };

    const onTouchStart = (event: TouchEvent) => {
      clearTimeout(press);
      if (event.touches.length !== 1) return end();
      ignoreClick = false;
      const touch = event.touches[0];
      start = point = { x: touch.clientX, y: touch.clientY };
      const index = indexOf(tileOf(event.target));
      if (index < 0) return;
      press = setTimeout(() => {
        navigator.vibrate?.(12);
        begin(index);
      }, LONG_PRESS);
    };
    const onTouchEnd = (event: TouchEvent) => {
      touchedAt = event.timeStamp;
      end();
    };
    const onTouchMove = (event: TouchEvent) => {
      const touch = event.touches[0];
      point = { x: touch.clientX, y: touch.clientY };
      if (sliding) event.preventDefault();
      else if (Math.hypot(point.x - start.x, point.y - start.y) > 10) clearTimeout(press);
    };
    const onMouseDown = (event: MouseEvent) => {
      // the mouse a browser imitates once the finger is lifted
      if (event.timeStamp - touchedAt < 800) return;
      ignoreClick = false;
      if (event.button !== 0 || !(current.current.keys.size > 0 || current.current.options.always) || event.shiftKey) return;
      const index = indexOf(tileOf(event.target));
      if (index < 0) return;
      start = { x: event.clientX, y: event.clientY };
      const onMove = (move: MouseEvent) => {
        point = { x: move.clientX, y: move.clientY };
        if (!sliding && Math.hypot(point.x - start.x, point.y - start.y) > 8) begin(index);
      };
      const onUp = () => {
        window.removeEventListener("mousemove", onMove);
        window.removeEventListener("mouseup", onUp);
        end();
      };
      window.addEventListener("mousemove", onMove);
      window.addEventListener("mouseup", onUp);
    };
    const onClick = (event: MouseEvent) => {
      const tile = tileOf(event.target);
      const index = indexOf(tile);
      if (index < 0 || (event.target as Element).closest("[data-own-click]")) return;
      if (ignoreClick) {
        ignoreClick = false;
        event.preventDefault();
        return;
      }
      const { keys: selected, options: now } = current.current;
      const selecting = enabled && (now.always || selected.size > 0 || (event.target as Element).closest("[data-check]"));
      if (selecting) {
        event.preventDefault();
        if (event.shiftKey && lastIndex.current !== null) {
          slide.current = { from: lastIndex.current, base: selected, adding: true };
          cover(index);
          slide.current = null;
        } else toggle(index);
      } else if (isPlainClick(event as unknown as React.MouseEvent)) {
        event.preventDefault();
        now.onOpen(index, tile!);
      }
    };
    // the menu of the browser on a long press
    const onContextMenu = (event: MouseEvent) => {
      if ((event as PointerEvent).pointerType !== "mouse" && tileOf(event.target)) event.preventDefault();
    };

    element.addEventListener("click", onClick);
    if (enabled) {
      element.addEventListener("touchstart", onTouchStart, { passive: true });
      element.addEventListener("touchmove", onTouchMove, { passive: false });
      element.addEventListener("touchend", onTouchEnd);
      element.addEventListener("touchcancel", onTouchEnd);
      element.addEventListener("mousedown", onMouseDown);
      element.addEventListener("contextmenu", onContextMenu);
    }
    return () => {
      end();
      element.removeEventListener("click", onClick);
      element.removeEventListener("touchstart", onTouchStart);
      element.removeEventListener("touchmove", onTouchMove);
      element.removeEventListener("touchend", onTouchEnd);
      element.removeEventListener("touchcancel", onTouchEnd);
      element.removeEventListener("mousedown", onMouseDown);
      element.removeEventListener("contextmenu", onContextMenu);
    };
  }, [container, cover, toggle, enabled]);

  const active = keys.size > 0;
  useBackToClose(active && !options.always, clear);
  useEffect(() => {
    if (!active) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== "Escape" || event.defaultPrevented || document.querySelector("dialog[open]")) return;
      event.preventDefault();
      clear();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [active, clear]);

  return useMemo(() => ({ keys, active, clear, toggle, set: (next: Iterable<string>) => setKeys(new Set(next)) }), [keys, active, clear, toggle]);
}

/** Two fingers moving apart or closer (or Ctrl and the wheel) over a grid : one step of tile size at a time. */
export function usePinchSteps(container: RefObject<HTMLElement | null>, onStep: (step: 1 | -1, x: number, y: number) => void) {
  const latest = useRef(onStep);
  latest.current = onStep;
  useEffect(() => {
    const element = container.current;
    if (!element) return;
    let distance = 0;
    const spread = (touches: TouchList) => Math.hypot(touches[0].clientX - touches[1].clientX, touches[0].clientY - touches[1].clientY);
    const onStart = (event: TouchEvent) => {
      distance = event.touches.length === 2 ? spread(event.touches) : 0;
    };
    const onMove = (event: TouchEvent) => {
      if (event.touches.length !== 2 || !distance) return;
      event.preventDefault();
      const ratio = spread(event.touches) / distance;
      if (ratio > 0.75 && ratio < 1.35) return;
      distance = spread(event.touches);
      latest.current(ratio > 1 ? 1 : -1, (event.touches[0].clientX + event.touches[1].clientX) / 2, (event.touches[0].clientY + event.touches[1].clientY) / 2);
    };
    let wheel = 0;
    const onWheel = (event: WheelEvent) => {
      if (!event.ctrlKey) return;
      event.preventDefault();
      wheel += event.deltaY;
      if (Math.abs(wheel) < 60) return;
      latest.current(wheel < 0 ? 1 : -1, event.clientX, event.clientY);
      wheel = 0;
    };
    element.addEventListener("touchstart", onStart, { passive: true });
    element.addEventListener("touchmove", onMove, { passive: false });
    element.addEventListener("wheel", onWheel, { passive: false });
    return () => {
      element.removeEventListener("touchstart", onStart);
      element.removeEventListener("touchmove", onMove);
      element.removeEventListener("wheel", onWheel);
    };
  }, [container]);
}
