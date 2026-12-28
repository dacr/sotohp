// The time scrubber : the sun of sotohp's logo, travelling down the side of the page as the years go by. Slid with a
// finger or a mouse it leads anywhere in the collection, the years placed by the number of photos they hold.
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type PointerEvent } from "react";
import { shortMonth } from "../lib/format";
import { monthOf, sectionAtY, yearMarks, type TimelineLayout } from "../lib/timeline-geometry";

interface ScrubberProps {
  layout: TimelineLayout;
  /** the height of the timeline at the top of the window, and how far it can go */
  y: number;
  max: number;
  moving: boolean;
  onSeek: (y: number) => void;
}

const MARK_SPACE = 24;

export function Scrubber({ layout, y, max, moving, onSeek }: ScrubberProps) {
  const track = useRef<HTMLDivElement>(null);
  const [height, setHeight] = useState(0);
  const [dragging, setDragging] = useState(false);
  const [pointer, setPointer] = useState<number | null>(null);
  const [recent, setRecent] = useState(false);
  const grab = useRef(0);

  useEffect(() => {
    const observer = new ResizeObserver(() => setHeight(track.current?.clientHeight ?? 0));
    observer.observe(track.current!);
    return () => observer.disconnect();
  }, []);

  // on a phone the sun only shows while the page moves, and a moment after
  useEffect(() => {
    if (moving || dragging) {
      setRecent(true);
      return;
    }
    const timer = setTimeout(() => setRecent(false), 1400);
    return () => clearTimeout(timer);
  }, [moving, dragging]);

  const marks = useMemo(() => {
    const kept: { year: string; at: number }[] = [];
    if (height === 0 || max <= 0) return kept;
    for (const mark of yearMarks(layout)) {
      const at = Math.min(1, mark.y / max) * height;
      if (at > height - 6 || (kept.length > 0 && at - kept[kept.length - 1].at < MARK_SPACE)) continue;
      kept.push({ year: mark.year, at });
    }
    return kept;
  }, [layout, height, max]);

  if (layout.total === 0) return <div ref={track} className="scrubber" />;

  const at = max > 0 ? Math.min(1, Math.max(0, y / max)) * height : 0;
  const titleAt = (position: number) => shortMonth(monthOf(layout.sections[sectionAtY(layout, (position / Math.max(1, height)) * max)].key));
  const seek = (position: number) => onSeek((Math.min(height, Math.max(0, position)) / Math.max(1, height)) * max);
  const positionOf = (event: PointerEvent) => event.clientY - track.current!.getBoundingClientRect().top;

  const onPointerDown = (event: PointerEvent<HTMLDivElement>) => {
    if (event.pointerType === "mouse" && event.button !== 0) return;
    const position = positionOf(event);
    const onSun = (event.target as Element).closest(".scrubber-sun");
    // a finger only takes the sun : the edge of the screen is also where one scrolls
    if (event.pointerType !== "mouse" && !onSun) return;
    grab.current = onSun ? position - at : 0;
    event.currentTarget.setPointerCapture(event.pointerId);
    event.preventDefault();
    setDragging(true);
    if (!onSun) seek(position);
    if (event.pointerType !== "mouse") navigator.vibrate?.(8);
  };
  const onPointerMove = (event: PointerEvent<HTMLDivElement>) => {
    if (dragging) seek(positionOf(event) - grab.current);
    else if (event.pointerType === "mouse") setPointer(positionOf(event));
  };
  const stop = () => setDragging(false);
  const onKeyDown = (event: KeyboardEvent) => {
    const step = { ArrowDown: 1, ArrowUp: -1, PageDown: 12, PageUp: -12 }[event.key];
    if (!step && event.key !== "Home" && event.key !== "End") return;
    event.preventDefault();
    event.stopPropagation();
    if (event.key === "Home") return onSeek(0);
    if (event.key === "End") return onSeek(max);
    let section = Math.min(layout.sections.length - 1, Math.max(0, sectionAtY(layout, y) + step!));
    // the next one may be beside this one
    while (step! > 0 && section + 1 < layout.sections.length && layout.tops[section] <= y) section++;
    onSeek(Math.min(max, layout.tops[section]));
  };

  const shown = dragging ? at : pointer;
  return (
    <div
      ref={track}
      className={`scrubber ${dragging ? "dragging" : ""} ${recent ? "recent" : ""}`}
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={stop}
      onPointerCancel={stop}
      onPointerLeave={() => setPointer(null)}
    >
      {marks.map((mark) => (
        <span key={mark.year} className="scrubber-year" style={{ top: mark.at }}>
          {mark.year}
        </span>
      ))}
      <span
        className="scrubber-sun"
        style={{ top: at }}
        role="slider"
        tabIndex={0}
        aria-label="Time"
        aria-orientation="vertical"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={Math.round((at / Math.max(1, height)) * 100)}
        aria-valuetext={titleAt(at)}
        onKeyDown={onKeyDown}
      />
      {shown !== null && (
        <span className="scrubber-date" style={{ top: shown }}>
          {titleAt(shown)}
        </span>
      )}
    </div>
  );
}
