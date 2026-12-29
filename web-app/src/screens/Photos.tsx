// The whole collection, newest first, one section per day.
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import type { Media } from "../lib/api-client";
import { usePortfoliosByOriginal } from "../lib/data";
import { bagTitle, monthTitle, placeName, plural, sectionTitle } from "../lib/format";
import { usePref } from "../lib/prefs";
import { replaceQuery, useRoute } from "../lib/router";
import { useTimelineStore } from "../lib/session";
import { USUAL_DENSITY, densitiesFor, layoutHeight, layoutTimeline, monthOf, offsetAtY, positionOf, sectionAtY, visibleRange } from "../lib/timeline-geometry";
import { useTimeline } from "../lib/timeline-store";
import { useKeptPlace, useKeys, useMeasure, useShort, useViewport, stopRestoringScroll } from "../ui/hooks";
import { Empty, IconButton, LoadError, MenuSheet, Spinner } from "../ui/kit";
import { PhotoTile } from "../ui/PhotoTile";
import { Scrubber } from "../ui/Scrubber";
import { usePinchSteps, useSelection } from "../ui/selection";
import { SelectionBar } from "../ui/SelectionBar";
import { TopBar } from "../ui/Shell";
import { onReveal, openPhoto } from "../viewer/source";
import { goToRandomPhoto, GoToPhotoSheet, lastPhoto, openInTimeline } from "./GoToPhoto";

export function Photos() {
  const store = useTimeline(useTimelineStore());
  const { query } = useRoute();
  const container = useRef<HTMLDivElement>(null);
  const { width, top } = useMeasure(container);
  const view = useViewport();
  const portfolios = usePortfoliosByOriginal();
  const short = useShort();
  const [density, setDensity] = usePref("app.photos.density", USUAL_DENSITY);
  const [highlighted, setHighlighted] = useState<string | null>(null);
  const [menu, setMenu] = useState<"menu" | "goto" | null>(null);
  const days = store.days;

  useEffect(() => void store.load(), [store]);

  const densities = useMemo(() => densitiesFor(width || 390, short), [width, short]);
  const level = Math.min(densities.length - 1, Math.max(0, density));
  const layout = useMemo(() => {
    const phone = width < 600;
    const compact = densities[level].group === "month";
    return layoutTimeline(days, Math.max(1, width), densities[level], compact || phone ? 2 : 4, phone ? 46 : 56);
  }, [days, width, densities, level]);
  const height = layoutHeight(layout);

  // -- the same photo stays under the eyes when the tiles change size, the window turns or photos arrive ---------------
  const shown = useRef({ layout });
  const before = shown.current.layout.total;
  const anchor = useKeptPlace(
    layout,
    view,
    (y) => (layout.total === 0 ? null : offsetAtY(layout, y - top)),
    (offset) => (layout.total === 0 ? 0 : top + positionOf(layout, Math.min(layout.total - 1, offset)).y),
    // the photos that arrive are the newest ones, most of the time
    (offset) => Math.max(0, offset + (before > 0 ? layout.total - before : 0))
  );
  useLayoutEffect(() => {
    shown.current = { layout };
  }, [layout]);

  const changeDensity = (step: 1 | -1, x?: number, y?: number) => {
    const next = Math.min(densities.length - 1, Math.max(0, level - step));
    if (next === level) return;
    if (y !== undefined && x !== undefined) {
      const tile = document.elementFromPoint(x, y)?.closest<HTMLElement>("[data-index]");
      if (tile && container.current?.contains(tile)) anchor.current = { item: Number(tile.dataset.index), dy: tile.getBoundingClientRect().top };
    }
    setDensity(next);
  };
  usePinchSteps(container, changeDensity);

  // -- what is in sight, and a screen more on each side ----------------------------------------------------------------
  const y = view.top - top;
  const range = useMemo(() => visibleRange(layout, y - view.height * 0.8, y + view.height * 1.8), [layout, y, view.height]);
  const lastTop = useRef(view.top);
  useEffect(() => {
    // flying over the years : nothing is asked for what is only passing by
    const jump = Math.abs(view.top - lastTop.current);
    lastTop.current = view.top;
    if (view.moving && jump > view.height * 1.5) return;
    store.want(range.first, range.last);
  }, [store, range, view, store.ready]);

  // -- selection and opening -------------------------------------------------------------------------------------------
  const selection = useSelection(container, {
    keyAt: (index) => store.peek(index)?.accessKey,
    onOpen: (index, tile) => {
      const media = store.peek(index);
      if (media) openPhoto({ kind: "timeline", index }, media.accessKey, tile);
    },
  });
  // the selected photos may be scrolled far away and forgotten by the store
  const selectedMedias = useRef(new Map<string, Media>());
  useEffect(() => {
    const known = selectedMedias.current;
    for (const key of known.keys()) if (!selection.keys.has(key)) known.delete(key);
    if (selection.keys.size > known.size)
      for (let offset = 0; offset < store.total && known.size < selection.keys.size; offset++) {
        const media = store.peek(offset);
        if (media && selection.keys.has(media.accessKey)) known.set(media.accessKey, media);
      }
  }, [selection.keys, store]);

  // -- jumps : a photo or a date in the address, the photo last shown by the viewer --------------------------------------
  const jumpTo = (offset: number, where = 0.35) => {
    const { layout: now } = shown.current;
    if (now.total === 0) return;
    stopRestoringScroll();
    window.scrollTo(0, top + positionOf(now, Math.min(now.total - 1, offset)).y - window.innerHeight * where);
  };
  const jump = useRef(jumpTo);
  jump.current = jumpTo;
  const photo = query.get("photo");
  const at = query.get("at");
  const bag = query.get("bag");
  const laidOut = width > 0 && store.ready;
  useEffect(() => {
    if (!laidOut || (!photo && !at)) return;
    let current = true;
    void (async () => {
      const search = photo ? store.locate(photo) : bag ? store.locateBag(bag, at!) : store.locateTime(at!);
      const offset = await search.catch(() => null);
      if (!current) return;
      if (offset !== null) {
        jump.current(offset, bag ? 0.18 : 0.35);
        if (photo) setHighlighted(photo);
      }
      replaceQuery({ photo: undefined, at: undefined, bag: undefined });
    })();
    return () => {
      current = false;
    };
  }, [laidOut, photo, at, bag, store]);
  useEffect(() => {
    if (!highlighted) return;
    const timer = setTimeout(() => setHighlighted(null), 2600);
    return () => clearTimeout(timer);
  }, [highlighted]);
  useEffect(
    () =>
      onReveal((id, index) => {
        const { layout: now } = shown.current;
        if (id !== "timeline" || now.total === 0) return;
        const { y, size } = positionOf(now, Math.min(now.total - 1, index));
        if (top + y < window.scrollY + 70 || top + y + size > window.scrollY + window.innerHeight - 80) jump.current(index, 0.4);
      }),
    [top]
  );

  useKeys(true, (event) => {
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    if (event.key === "+" || event.key === "=") changeDensity(1);
    else if (event.key === "-") changeDensity(-1);
  });

  // -- rendering -------------------------------------------------------------------------------------------------------
  const tiles = [];
  for (let offset = range.first; offset <= range.last; offset++) {
    const position = positionOf(layout, offset);
    const media = store.peek(offset);
    const style = { transform: `translate(${position.x}px, ${position.y}px)`, width: position.size, height: position.size };
    tiles.push(
      media ? (
        <PhotoTile key={media.accessKey} media={media} index={offset} size={position.size} x={position.x} y={position.y} selected={selection.keys.has(media.accessKey)} highlighted={highlighted === media.accessKey} inPortfolio={portfolios.has(media.original.id)} />
      ) : (
        <span key={offset} className="tile tile-empty" style={style} />
      )
    );
  }
  const last = lastPhoto();
  const current = layout.total > 0 ? layout.sections[sectionAtY(layout, Math.max(0, y + 60))] : null;

  return (
    <div className={`photos ${selection.active ? "selecting" : ""}`}>
      {selection.active ? (
        <SelectionBar count={selection.keys.size} medias={() => [...selectedMedias.current.values()]} onClear={selection.clear} />
      ) : (
        <TopBar
          className="photos-bar"
          title={current ? monthTitle(monthOf(current.key)) : "Photos"}
          actions={
            <>
              <IconButton icon="zoomOut" label="Smaller tiles" className="wide-only" disabled={level === densities.length - 1} onClick={() => changeDensity(-1)} />
              <IconButton icon="zoomIn" label="Larger tiles" className="wide-only" disabled={level === 0} onClick={() => changeDensity(1)} />
              <IconButton icon="more" label="More" onClick={() => setMenu("menu")} />
            </>
          }
        />
      )}
      <div ref={container} className="timeline" style={{ height }}>
        {range.sections.map((index) => {
          const section = layout.sections[index];
          const first = store.peek(section.offset);
          // where the day begins : its bag tells more than its date
          const about = densities[level].group === "day" ? bagTitle(first?.bag?.name) || placeName(first?.place) : "";
          return (
            <h2 key={section.key} className="day" style={{ transform: `translate(${layout.lefts[index]}px, ${layout.tops[index]}px)`, width: layout.widths[index], height: layout.header }}>
              <span className="day-date">{sectionTitle(section.key, layout.widths[index] < 280)}</span>
              {layout.widths[index] >= 280 && <span className="day-about">{about || plural(section.count, "photo")}</span>}
            </h2>
          );
        })}
        {tiles}
      </div>
      {!store.ready && !store.error && <Spinner label="Opening your photos" />}
      {!store.ready && !!store.error && <LoadError what="your photos" error={store.error} retry={() => void store.load(true)} />}
      {store.ready && store.total === 0 && (
        <Empty icon="photos" title="No photo yet">
          <p>Add a store in Settings, then run a synchronization: the photos it finds show up here.</p>
        </Empty>
      )}
      <Scrubber layout={layout} y={Math.max(0, y)} max={Math.max(1, height + top - view.height)} moving={view.moving} onSeek={(to) => window.scrollTo(0, to + (to > 0 ? top : 0))} />
      {menu === "menu" && (
        <MenuSheet
          title="Photos"
          onClose={() => setMenu(null)}
          items={[
            { icon: "zoomIn", label: "Larger tiles", disabled: level === 0, onSelect: () => changeDensity(1) },
            { icon: "zoomOut", label: "Smaller tiles", disabled: level === densities.length - 1, onSelect: () => changeDensity(-1) },
            { icon: "first", label: "Newest photo", onSelect: () => jumpTo(0, 0.9) },
            { icon: "last", label: "Oldest photo", onSelect: () => jumpTo(layout.total - 1, 0.6) },
            { icon: "shuffle", label: "Open a random photo", onSelect: () => goToRandomPhoto(store) },
            !!last && { icon: "photos", label: "Open the last photo viewed", onSelect: () => openInTimeline(store, last) },
            { icon: "goto", label: "Go to a date or a photo", onSelect: () => setMenu("goto") },
          ]}
        />
      )}
      {menu === "goto" && <GoToPhotoSheet onClose={() => setMenu(null)} />}
    </div>
  );
}
