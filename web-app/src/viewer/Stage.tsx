// The photo shown, with its neighbours on each side : swiped with a finger, zoomed with two or a double tap, dragged
// down to close. The movements are written straight to the elements, React only hears of what they lead to.
import { forwardRef, useEffect, useImperativeHandle, useLayoutEffect, useRef, useState, type ReactNode } from "react";
import type { BoundingBox, Media } from "../lib/api-client";
import { displayRotationDegrees } from "../lib/orientation";
import { useApi } from "../lib/session";
import { openedSize } from "./source";
import { bounded, fit, lacksDetail, NO_ZOOM, zoomAt, type Size, type Zoom } from "./zoom";

export interface StageHandle {
  zoomBy: (factor: number) => void;
  resetZoom: () => void;
  pan: (x: number, y: number) => void;
  isZoomed: () => boolean;
}

export interface Slide {
  /** when the same photo may come several times */
  id?: string;
  accessKey: string;
  media?: Media;
  /** only this part of the photo is shown, in fractions of the image before the user turned it */
  crop?: BoundingBox;
}

const idOf = (slide: Slide) => slide.id ?? slide.accessKey;

interface StageProps {
  previous?: Slide;
  current: Slide;
  next?: Slide;
  /** drawn over the current photo, in its frame : positions in percent */
  overlay?: ReactNode;
  /** the seconds of the slow movement of a slideshow */
  drift?: number;
  /** nothing but the overlay takes the pointer */
  frozen?: boolean;
  onMove: (step: 1 | -1) => void;
  onTap: () => void;
  onDismiss: () => void;
  onSwipeUp: () => void;
  onZoomed: (zoomed: boolean) => void;
}

const SLIDE_GAP = 24;
const SLIDE_TIME = 240;
// decoding more than that is beyond what phones accept for an image ; computers can do with the large panoramas
const maxOriginalPixels = () => (window.matchMedia("(pointer: fine)").matches ? 120_000_000 : 60_000_000);
// a photo only passed by does not need its original
const DETAIL_DELAY = 350;
const AT_REST = 300;

const landings = new WeakMap<HTMLElement, ReturnType<typeof setTimeout>>();

/**
 * While it moves, the photo is a drawing carried by the graphics card : smooth, but a drawing made before the zoom is
 * only enlarged by it. Once at rest it is drawn again at its new size, with all the details of the file.
 */
function carry(box: HTMLElement) {
  box.style.willChange = "transform";
  clearTimeout(landings.get(box));
  landings.set(
    box,
    setTimeout(() => (box.style.willChange = ""), AT_REST)
  );
}

export const Stage = forwardRef<StageHandle, StageProps>(function Stage({ previous, current, next, overlay, drift, frozen, onMove, onTap, onDismiss, onSwipeUp, onZoomed }, ref) {
  const stage = useRef<HTMLDivElement>(null);
  const track = useRef<HTMLDivElement>(null);
  const [view, setView] = useState<Size>({ width: window.innerWidth, height: window.innerHeight });
  const [zoomed, setZoomed] = useState(false);
  const zoom = useRef<Zoom>(NO_ZOOM);
  const photo = useRef<Size>({ width: 0, height: 0 });
  const viewNow = useRef(view);
  viewNow.current = view;
  const latest = useRef({ onMove, onTap, onDismiss, onSwipeUp, onZoomed, hasPrevious: !!previous, hasNext: !!next, frozen });
  latest.current = { onMove, onTap, onDismiss, onSwipeUp, onZoomed, hasPrevious: !!previous, hasNext: !!next, frozen };

  useLayoutEffect(() => {
    const element = stage.current!;
    const measure = () => setView({ width: element.clientWidth, height: element.clientHeight });
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    return () => observer.disconnect();
  }, []);

  const applyZoom = useRef((_next: Zoom, _smooth?: boolean) => {});
  applyZoom.current = (to, smooth) => {
    zoom.current = to;
    const box = track.current?.querySelector<HTMLElement>(".slide.current .photo-box");
    if (box) {
      carry(box);
      box.style.transition = smooth ? "transform 200ms cubic-bezier(.2,.7,.2,1)" : "none";
      box.style.transform = to === NO_ZOOM ? "" : `translate(${to.x}px, ${to.y}px) scale(${to.scale})`;
      box.style.setProperty("--unzoom", String(1 / to.scale));
    }
    const now = to.scale > 1.01;
    if (now !== zoomed) {
      setZoomed(now);
      latest.current.onZoomed(now);
    }
  };

  // another photo : its slide is the middle one now, and nothing is zoomed any more
  useLayoutEffect(() => {
    const element = track.current!;
    element.style.transition = "none";
    element.style.transform = "";
    stage.current!.style.setProperty("--fade", "1");
    for (const box of element.querySelectorAll<HTMLElement>(".photo-box")) {
      box.style.transition = "none";
      box.style.transform = "";
      box.style.removeProperty("--unzoom");
    }
    applyZoom.current(NO_ZOOM);
  }, [current.id, current.accessKey]);
  useEffect(() => {
    applyZoom.current(NO_ZOOM);
  }, [view]);
  const measurePhoto = (size: Size) => {
    photo.current = size;
  };

  useImperativeHandle(
    ref,
    () => ({
      zoomBy: (factor) => applyZoom.current(settle(zoomAt(zoom.current, factor, { x: 0, y: 0 }), photo.current, viewNow.current), true),
      resetZoom: () => applyZoom.current(NO_ZOOM, true),
      pan: (x, y) => applyZoom.current(settle({ ...zoom.current, x: zoom.current.x + x, y: zoom.current.y + y }, photo.current, viewNow.current), true),
      isZoomed: () => zoom.current.scale > 1.01,
    }),
    []
  );

  useEffect(() => {
    const element = stage.current!;
    const pointers = new Map<number, { x: number; y: number }>();
    type Mode = "idle" | "undecided" | "swipe" | "dismiss" | "up" | "pan" | "pinch";
    let mode: Mode = "idle";
    let start = { x: 0, y: 0, time: 0 };
    let last = { x: 0, y: 0, time: 0 };
    let speed = { x: 0, y: 0 };
    let from: Zoom = NO_ZOOM;
    let pinch = { distance: 1, x: 0, y: 0 };
    let lastTap = { time: 0, x: 0, y: 0 };
    let tapTimer: ReturnType<typeof setTimeout> | undefined;
    let sliding = false;
    let glide = 0;
    // a face can be tapped, but swiping or pinching may well start on it
    let onButton = false;
    let dragged = false;

    const center = (x: number, y: number) => {
      const box = element.getBoundingClientRect();
      return { x: x - box.left - box.width / 2, y: y - box.top - box.height / 2 };
    };
    const moveTrack = (x: number, smooth: boolean) => {
      track.current!.style.transition = smooth ? `transform ${SLIDE_TIME}ms cubic-bezier(.2,.7,.2,1)` : "none";
      track.current!.style.transform = x ? `translateX(${x}px)` : "";
    };
    const box = () => track.current!.querySelector<HTMLElement>(".slide.current .photo-box");
    const pull = (x: number, y: number, smooth: boolean) => {
      const element = box();
      if (!element) return;
      const share = Math.min(1, Math.max(0, y) / viewNow.current.height);
      carry(element);
      element.style.transition = smooth ? "transform 200ms cubic-bezier(.2,.7,.2,1)" : "none";
      element.style.transform = y ? `translate(${x}px, ${y}px) scale(${1 - share * 0.5})` : "";
      stage.current!.style.setProperty("--fade", String(1 - share * 1.6));
    };
    const slideTo = (step: 1 | -1) => {
      sliding = true;
      moveTrack(-step * (viewNow.current.width + SLIDE_GAP), true);
      setTimeout(() => {
        sliding = false;
        latest.current.onMove(step);
      }, SLIDE_TIME);
    };
    const doubleTap = (x: number, y: number) => {
      const zoomedNow = zoom.current.scale > 1.01;
      applyZoom.current(zoomedNow ? NO_ZOOM : bounded(zoomAt(NO_ZOOM, 2.5, center(x, y)), photo.current, viewNow.current), true);
    };
    const startPinch = () => {
      const [a, b] = [...pointers.values()];
      mode = "pinch";
      from = zoom.current;
      pinch = { distance: Math.max(20, Math.hypot(a.x - b.x, a.y - b.y)), ...center((a.x + b.x) / 2, (a.y + b.y) / 2) };
    };

    const onDown = (event: PointerEvent) => {
      if (latest.current.frozen || (event.target as Element).closest("[data-own-gesture]")) return;
      if (event.pointerType === "mouse" && event.button !== 0) return;
      cancelAnimationFrame(glide);
      if (sliding) return;
      if (pointers.size === 0) {
        onButton = !!(event.target as Element).closest("button, a");
        dragged = false;
      }
      // its click would be lost
      if (!onButton) element.setPointerCapture(event.pointerId);
      pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
      if (pointers.size === 2) {
        dragged = true;
        clearTimeout(tapTimer);
        moveTrack(0, false);
        pull(0, 0, false);
        startPinch();
        return;
      }
      if (pointers.size > 2) return;
      mode = "undecided";
      from = zoom.current;
      start = { x: event.clientX, y: event.clientY, time: event.timeStamp };
      last = { ...start };
      speed = { x: 0, y: 0 };
    };

    const onMovePointer = (event: PointerEvent) => {
      if (!pointers.has(event.pointerId)) return;
      pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
      if (mode === "pinch") {
        if (pointers.size < 2) return;
        const [a, b] = [...pointers.values()];
        const middle = center((a.x + b.x) / 2, (a.y + b.y) / 2);
        const scaled = zoomAt(from, Math.hypot(a.x - b.x, a.y - b.y) / pinch.distance, pinch);
        applyZoom.current({ ...scaled, x: scaled.x + middle.x - pinch.x, y: scaled.y + middle.y - pinch.y });
        return;
      }
      const x = event.clientX - start.x;
      const y = event.clientY - start.y;
      if (mode === "undecided") {
        if (Math.hypot(x, y) < 8) return;
        dragged = true;
        if (onButton) element.setPointerCapture(event.pointerId);
        const wide = Math.abs(x) > Math.abs(y);
        if (from.scale > 1.01) {
          // at the side of a zoomed photo, going further leads to its neighbour
          const room = (photo.current.width * from.scale - viewNow.current.width) / 2 - Math.abs(from.x);
          const outwards = Math.sign(x) === Math.sign(from.x) || room <= 1;
          mode = wide && outwards && room <= 1 && event.pointerType !== "mouse" ? "swipe" : "pan";
        } else if (wide) mode = "swipe";
        else mode = y > 0 ? "dismiss" : "up";
      }
      const elapsed = event.timeStamp - last.time;
      if (elapsed > 0) speed = { x: speed.x * 0.4 + ((event.clientX - last.x) / elapsed) * 0.6, y: speed.y * 0.4 + ((event.clientY - last.y) / elapsed) * 0.6 };
      last = { x: event.clientX, y: event.clientY, time: event.timeStamp };
      if (mode === "swipe") {
        const blocked = (x > 0 && !latest.current.hasPrevious) || (x < 0 && !latest.current.hasNext);
        moveTrack(blocked ? x * 0.25 : x, false);
      } else if (mode === "dismiss") pull(x, Math.max(0, y), false);
      else if (mode === "pan") applyZoom.current(bounded({ ...from, x: from.x + x, y: from.y + y }, photo.current, viewNow.current));
    };

    const onUp = (event: PointerEvent) => {
      if (!pointers.delete(event.pointerId)) return;
      if (mode === "pinch") {
        if (pointers.size > 0) return;
        mode = "idle";
        applyZoom.current(settle(zoom.current, photo.current, viewNow.current), true);
        return;
      }
      if (pointers.size > 0) return;
      const x = event.clientX - start.x;
      const y = event.clientY - start.y;
      const ended = mode;
      mode = "idle";
      const fresh = event.timeStamp - last.time < 80;
      if (event.type === "pointercancel") {
        moveTrack(0, true);
        if (ended === "dismiss") pull(0, 0, true);
        return;
      }
      if (ended === "undecided") {
        if (onButton || event.timeStamp - start.time > 500) return;
        const again = event.timeStamp - lastTap.time < 300 && Math.hypot(event.clientX - lastTap.x, event.clientY - lastTap.y) < 40;
        clearTimeout(tapTimer);
        if (again) {
          lastTap = { time: 0, x: 0, y: 0 };
          doubleTap(event.clientX, event.clientY);
        } else {
          lastTap = { time: event.timeStamp, x: event.clientX, y: event.clientY };
          tapTimer = setTimeout(() => latest.current.onTap(), 300);
        }
      } else if (ended === "swipe") {
        const step = x < 0 ? 1 : -1;
        const possible = step === 1 ? latest.current.hasNext : latest.current.hasPrevious;
        const flick = fresh && Math.abs(speed.x) > 0.35 && Math.sign(speed.x) === Math.sign(x);
        if (possible && (Math.abs(x) > viewNow.current.width * 0.35 || flick)) slideTo(step);
        else moveTrack(0, true);
      } else if (ended === "dismiss") {
        if (y > viewNow.current.height * 0.18 || (fresh && speed.y > 0.5 && y > 40)) latest.current.onDismiss();
        else pull(0, 0, true);
      } else if (ended === "up") {
        if (y < -50) latest.current.onSwipeUp();
      } else if (ended === "pan" && fresh) {
        // the photo goes on a little after the finger
        let { x: vx, y: vy } = speed;
        let before = performance.now();
        const step = (now: number) => {
          const elapsed = now - before;
          before = now;
          vx *= Math.exp(-elapsed / 220);
          vy *= Math.exp(-elapsed / 220);
          applyZoom.current(bounded({ ...zoom.current, x: zoom.current.x + vx * elapsed, y: zoom.current.y + vy * elapsed }, photo.current, viewNow.current));
          if (Math.hypot(vx, vy) > 0.02) glide = requestAnimationFrame(step);
        };
        glide = requestAnimationFrame(step);
      }
    };

    const onClick = (event: MouseEvent) => {
      if (!dragged) return;
      dragged = false;
      event.preventDefault();
      event.stopPropagation();
    };

    const onWheel = (event: WheelEvent) => {
      if ((event.target as Element).closest("[data-own-gesture]")) return;
      event.preventDefault();
      const factor = Math.exp(-event.deltaY * (event.deltaMode === 1 ? 0.05 : event.ctrlKey ? 0.01 : 0.002));
      applyZoom.current(settle(zoomAt(zoom.current, factor, center(event.clientX, event.clientY)), photo.current, viewNow.current));
    };

    element.addEventListener("pointerdown", onDown);
    element.addEventListener("pointermove", onMovePointer);
    element.addEventListener("pointerup", onUp);
    element.addEventListener("pointercancel", onUp);
    element.addEventListener("click", onClick, true);
    element.addEventListener("wheel", onWheel, { passive: false });
    return () => {
      clearTimeout(tapTimer);
      cancelAnimationFrame(glide);
      element.removeEventListener("pointerdown", onDown);
      element.removeEventListener("pointermove", onMovePointer);
      element.removeEventListener("pointerup", onUp);
      element.removeEventListener("pointercancel", onUp);
      element.removeEventListener("click", onClick, true);
      element.removeEventListener("wheel", onWheel);
    };
  }, []);

  const slides = [previous && { slide: previous, place: -1 }, { slide: current, place: 0 }, next && { slide: next, place: 1 }].filter((entry) => !!entry);
  return (
    <div ref={stage} className={`stage ${zoomed ? "zoomed" : ""}`}>
      <div ref={track} className="stage-track">
        {slides.map(({ slide, place }) => (
          <div key={idOf(slide)} className={`slide ${place === 0 ? "current" : ""}`} aria-hidden={place !== 0} style={{ transform: place ? `translateX(calc(${place * 100}% + ${place * SLIDE_GAP}px))` : undefined }}>
            <PhotoSlide slide={slide} view={view} active={place === 0} zoomed={place === 0 && zoomed} drift={place === 0 ? drift : undefined} overlay={place === 0 ? overlay : undefined} onSize={place === 0 ? measurePhoto : undefined} />
          </div>
        ))}
      </div>
    </div>
  );
});

function settle(zoom: Zoom, photo: Size, view: Size): Zoom {
  const next = bounded(zoom, photo, view);
  return next.scale <= 1.01 ? NO_ZOOM : next;
}

/** One photo, as large as the window lets it be : its miniature, the reduced image, then the original when more pixels are needed. */
function PhotoSlide({ slide, view, active, zoomed, drift, overlay, onSize }: { slide: Slide; view: Size; active: boolean; zoomed: boolean; drift?: number; overlay?: ReactNode; onSize?: (size: Size) => void }) {
  const api = useApi();
  const [natural, setNatural] = useState<Size | null>(() => (openedSize?.accessKey === slide.accessKey ? openedSize : null));
  const [loaded, setLoaded] = useState(false);
  const [failed, setFailed] = useState(false);
  const [originalLoaded, setOriginalLoaded] = useState(false);
  /** the longest side of the reduced image, in pixels */
  const [reduced, setReduced] = useState(0);
  const [detailed, setDetailed] = useState(false);
  const [neighbour, setNeighbour] = useState(active);
  // the neighbours come after the photo shown
  useEffect(() => {
    if (active) return setNeighbour(true);
    const timer = setTimeout(() => setNeighbour(true), 250);
    return () => clearTimeout(timer);
  }, [active]);

  const rotation = displayRotationDegrees(slide.media);
  const turned = rotation === 90 || rotation === 270;
  const dimension = slide.media?.original.dimension;
  const pixels = dimension ? dimension.width * dimension.height : 0;
  const crop = slide.crop && slide.crop.width > 0 && slide.crop.height > 0 ? slide.crop : null;
  const part = natural && crop ? { width: natural.width * crop.width, height: natural.height * crop.height } : natural;
  const upright = part && (turned ? { width: part.height, height: part.width } : part);
  // a photo of a few hundred pixels is not stretched over a large screen
  const largest = dimension ? Math.max(dimension.width * (crop?.width ?? 1), dimension.height * (crop?.height ?? 1)) : Infinity;
  const upscale = upright && largest < 1000 ? Math.max(1, (largest * 1.5) / Math.max(upright.width, upright.height)) : Infinity;
  const size = upright ? fit(upright, view, upscale) : { width: 0, height: 0 };
  useLayoutEffect(() => {
    onSize?.(size);
  });

  // the frame is turned, the image only placed in it
  const frame = turned ? { width: size.height, height: size.width } : size;
  const frameStyle = { width: frame.width, height: frame.height, transform: `translate(-50%, -50%)${rotation ? ` rotate(${rotation}deg)` : ""}` };
  const style = crop ? { width: `${100 / crop.width}%`, height: `${100 / crop.height}%`, left: `${(-100 * crop.x) / crop.width}%`, top: `${(-100 * crop.y) / crop.height}%` } : undefined;
  // on a big or dense screen the reduced image falls short even without any zoom
  const shown = Math.max(frame.width / (crop?.width ?? 1), frame.height / (crop?.height ?? 1)) * window.devicePixelRatio;
  const short = active && !!dimension && lacksDetail(shown, reduced, Math.max(dimension.width, dimension.height));
  useEffect(() => {
    if (!short) return setDetailed(false);
    const timer = setTimeout(() => setDetailed(true), DETAIL_DELAY);
    return () => clearTimeout(timer);
  }, [short]);
  const showOriginal = (zoomed || detailed) && pixels > 0 && pixels <= maxOriginalPixels();
  const measured = (element: HTMLImageElement) => element.naturalWidth > 0 && setNatural((old) => (old && Math.abs(old.width / old.height - element.naturalWidth / element.naturalHeight) < 0.003 ? old : { width: element.naturalWidth, height: element.naturalHeight }));

  return (
    <div className={`photo-box ${drift ? "drifting" : ""}`} style={{ width: size.width, height: size.height, ...(drift ? { animationDuration: `${drift}s` } : {}) }}>
      <div className="photo-frame" style={frameStyle}>
      <img className="photo-layer" style={style} src={api.mediaMiniatureUrl(slide.accessKey)} alt="" draggable={false} onLoad={(event) => measured(event.currentTarget)} />
      {neighbour && (
        <img
          className={`photo-layer sharp ${loaded ? "loaded" : ""}`}
          style={style}
          src={api.mediaNormalizedUrl(slide.accessKey)}
          alt={slide.media?.description || slide.media?.autoDescription || (active ? "Photo" : "")}
          draggable={false}
          decoding="async"
          onLoad={(event) => {
            measured(event.currentTarget);
            setReduced(Math.max(event.currentTarget.naturalWidth, event.currentTarget.naturalHeight));
            setLoaded(true);
          }}
          onError={() => setFailed(true)}
        />
      )}
      {showOriginal && <img className={`photo-layer sharp ${originalLoaded ? "loaded" : ""}`} style={style} src={api.mediaOriginalUrl(slide.accessKey)} alt="" draggable={false} decoding="async" onLoad={() => setOriginalLoaded(true)} />}
      </div>
      {failed && !natural && <p className="photo-missing">This photo cannot be shown</p>}
      {size.width > 0 && overlay}
    </div>
  );
}
