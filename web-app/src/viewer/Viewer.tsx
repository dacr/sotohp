// A photo in full, over the screen it was opened from. Next means the next tile of that screen : in the timeline, an
// older photo.
import { useQueryClient } from "@tanstack/react-query";
import { useCallback, useEffect, useRef, useState } from "react";
import type { DetectedFace, Media } from "../lib/api-client";
import { useMedia, useMediaActions, useMediaFaces, useOriginalKey, usePortfoliosByOriginal } from "../lib/data";
import { downloadOriginals } from "../lib/download";
import { useFaceActions } from "../lib/faces";
import { bagTitle, mediaDate, placeName } from "../lib/format";
import { usePref } from "../lib/prefs";
import { leave, navigate, replacePath, useBackToClose } from "../lib/router";
import { useApi, useTimelineStore } from "../lib/session";
import { useTimeline } from "../lib/timeline-store";
import { GoToPhotoSheet, rememberPhoto } from "../screens/GoToPhoto";
import { useKeys, useNarrow } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { attempt, copyText, IconButton, MenuSheet, Segmented, Sheet } from "../ui/kit";
import { PortfolioPicker } from "../ui/PortfolioPicker";
import { DrawBox, FacesLayer } from "./FacesLayer";
import { FaceEditor } from "./FaceEditor";
import { InfoPanel } from "./InfoPanel";
import { MediaEditor } from "./MediaEditor";
import { closePhoto, reveal, setViewerSource, viewerSource, type ViewerItem, type ViewerSource } from "./source";
import { Stage, type StageHandle } from "./Stage";

type Panel = "menu" | "edit" | "portfolio" | "slideshow" | "goto" | null;
type SlideshowOrder = "older" | "newer" | "random";

/** The item at a place of what the viewer goes through, read when needed. */
function useItem(source: ViewerSource | null, index: number): ViewerItem | undefined {
  const store = useTimeline(useTimelineStore());
  const listed = source?.kind === "list" ? source.items[index] : undefined;
  const { data: resolved } = useOriginalKey(listed && !listed.accessKey ? listed.originalId : undefined);
  const inTimeline = source?.kind === "timeline" && index >= 0 && index < store.total;
  const media = inTimeline ? store.peek(index) : undefined;
  const missing = inTimeline && !media;
  useEffect(() => {
    if (missing) void store.at(index).catch(() => {});
  }, [missing, store, index]);
  if (media) return { accessKey: media.accessKey, media };
  if (!listed) return undefined;
  const accessKey = listed.accessKey ?? resolved ?? undefined;
  return accessKey ? { ...listed, accessKey } : undefined;
}

export function Viewer({ accessKey }: { accessKey: string }) {
  const api = useApi();
  const qc = useQueryClient();
  const store = useTimeline(useTimelineStore());
  const narrow = useNarrow();
  const stage = useRef<StageHandle>(null);
  const root = useRef<HTMLDivElement>(null);

  const [source, setSource] = useState<ViewerSource | null>(viewerSource);
  const index = source?.index ?? 0;
  const length = source ? (source.kind === "timeline" ? store.total : source.items.length) : 0;

  // -- where the photo of the address is, for a link, a reload or the back button -----------------------------------------
  const shownKey = useRef<string | null>(null);
  useEffect(() => {
    if (shownKey.current === accessKey) return;
    shownKey.current = accessKey;
    const current = viewerSource();
    const item = current && (current.kind === "timeline" ? store.peek(current.index) : current.items[current.index]);
    if (current && item && (item.accessKey === accessKey || !item.accessKey)) return setSource(current);
    const place = current?.kind === "list" ? current.items.findIndex((candidate) => candidate.accessKey === accessKey) : -1;
    if (current?.kind === "list" && place >= 0) return setSource(setViewerSource({ ...current, index: place }));
    setSource(null);
    let still = true;
    void store
      .locate(accessKey)
      .catch(() => null)
      .then((found) => {
        if (!still || shownKey.current !== accessKey) return;
        setSource(setViewerSource(found === null ? { kind: "list", id: "alone", items: [{ accessKey }], index: 0 } : { kind: "timeline", index: found }));
        reveal();
      });
    return () => {
      still = false;
    };
  }, [accessKey, store]);

  const itemHere = useItem(source, index);
  const before = useItem(source, index - 1);
  const after = useItem(source, index + 1);
  const { data: media, error } = useMedia(accessKey, itemHere?.media);
  const portfolios = usePortfoliosByOriginal();
  const inPortfolio = !!media && portfolios.has(media.original.id);

  const goTo = useCallback(
    async (to: number, from = viewerSource()) => {
      if (!from) return;
      let key: string | undefined;
      if (from.kind === "timeline") key = (await store.at(to).catch(() => undefined))?.accessKey;
      else {
        const item = from.items[to];
        key = item?.accessKey ?? (item?.originalId ? (qc.getQueryData<string | null>(["state", item.originalId]) ?? (await api.getState(item.originalId).catch(() => null))?.mediaAccessKey) : undefined) ?? undefined;
      }
      if (!key) return;
      shownKey.current = key;
      setSource(setViewerSource({ ...from, index: to }));
      replacePath(`/photo/${key}`);
      reveal();
    },
    [api, qc, store]
  );
  const move = (step: 1 | -1) => {
    if (index + step >= 0 && index + step < length) void goTo(index + step);
  };
  const random = () => length > 1 && void goTo(Math.floor(Math.random() * length));

  useEffect(() => {
    rememberPhoto(accessKey);
  }, [accessKey]);
  useEffect(() => {
    if (media) document.title = `${mediaDate(media)} - sotohp`;
  }, [media]);

  // -- what is shown around the photo ---------------------------------------------------------------------------------------
  const [chrome, setChrome] = useState(true);
  const [zoomed, setZoomed] = useState(false);
  const [panel, setPanel] = useState<Panel>(null);
  const [wideInfo, setWideInfo] = usePref("app.viewer.info", false);
  const [sheetInfo, setSheetInfo] = useState(false);
  const infoShown = narrow ? sheetInfo : wideInfo;
  const setInfo = (shown: boolean) => (narrow ? setSheetInfo(shown) : setWideInfo(shown));
  useBackToClose(narrow && sheetInfo, () => setSheetInfo(false));

  const [showFaces, setShowFaces] = usePref("app.viewer.faces", false);
  const [editedFace, setEditedFace] = useState<DetectedFace | null>(null);
  const [drawing, setDrawing] = useState(false);
  useBackToClose(drawing, () => setDrawing(false));
  const { data: faces } = useMediaFaces(accessKey, showFaces || infoShown || drawing);
  const facesChanged = () => void qc.invalidateQueries({ queryKey: ["mediaFaces", accessKey] });
  const { create } = useFaceActions();

  const [fullscreen, setFullscreen] = useState(false);
  useEffect(() => {
    const onChange = () => setFullscreen(!!document.fullscreenElement);
    document.addEventListener("fullscreenchange", onChange);
    return () => document.removeEventListener("fullscreenchange", onChange);
  }, []);
  const canFullscreen = !!document.fullscreenEnabled;
  const toggleFullscreen = () => void (document.fullscreenElement ? document.exitFullscreen() : root.current?.requestFullscreen({ navigationUI: "hide" }))?.catch(() => {});

  const close = useCallback(() => {
    if (document.fullscreenElement) void document.exitFullscreen().catch(() => {});
    closePhoto(() => leave("/"));
  }, []);

  // -- slideshow --------------------------------------------------------------------------------------------------------------
  const [seconds, setSeconds] = usePref("app.slideshow.seconds", 10);
  const [order, setOrder] = usePref<SlideshowOrder>("app.slideshow.order", "older");
  const [playing, setPlaying] = useState(false);
  const stopPlaying = useCallback(() => setPlaying(false), []);
  useBackToClose(playing, stopPlaying);
  const advance = useRef(() => {});
  advance.current = () => {
    if (order === "random") return random();
    const step = order === "older" ? 1 : -1;
    void goTo((index + step + length) % length);
  };
  useEffect(() => {
    if (!playing) return;
    const timer = setTimeout(() => advance.current(), seconds * 1000);
    return () => clearTimeout(timer);
  }, [playing, seconds, accessKey]);
  useEffect(() => {
    if (!playing || !("wakeLock" in navigator)) return;
    let lock: WakeLockSentinel | null = null;
    let done = false;
    const keepAwake = () => void navigator.wakeLock.request("screen").then((next) => (done ? void next.release() : (lock = next))).catch(() => {});
    const onVisible = () => document.visibilityState === "visible" && keepAwake();
    keepAwake();
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      done = true;
      document.removeEventListener("visibilitychange", onVisible);
      void lock?.release().catch(() => {});
    };
  }, [playing]);
  const play = () => {
    stage.current?.resetZoom();
    setSheetInfo(false);
    setChrome(false);
    setPlaying(true);
    if (canFullscreen && !document.fullscreenElement) toggleFullscreen();
  };

  // the mouse brings the buttons back, they leave when it rests during a slideshow or in full screen
  const quiet = playing || fullscreen;
  useEffect(() => {
    if (!quiet) return setChrome(true);
    let timer: ReturnType<typeof setTimeout>;
    const rest = () => {
      clearTimeout(timer);
      timer = setTimeout(() => setChrome(false), 2500);
    };
    const onMove = (event: PointerEvent) => {
      if (event.pointerType !== "mouse") return;
      setChrome(true);
      rest();
    };
    rest();
    window.addEventListener("pointermove", onMove);
    return () => {
      clearTimeout(timer);
      window.removeEventListener("pointermove", onMove);
    };
  }, [quiet]);

  // -- actions ----------------------------------------------------------------------------------------------------------------
  const { star, rotate } = useMediaActions();
  const toggleStar = () => media && void attempt(() => star(media, !media.starred), "The star was not changed");
  const turn = (degrees: 90 | -90) => media && void attempt(() => rotate(media, degrees), "The photo was not turned");
  const download = () => media && void downloadOriginals(api, [media]);
  const useAsOwnerCover = async (photo: Media) => {
    const photoStore = await api.getStore(photo.original.storeId);
    await api.setOwnerCover(photoStore.ownerId, photo.accessKey);
  };

  useKeys(panel === null && !editedFace, (event) => {
    if (event.altKey || event.metaKey || (event.ctrlKey && event.key !== "0")) return;
    const zoomedNow = stage.current?.isZoomed();
    const actions: Record<string, () => void> = {
      ArrowRight: () => (zoomedNow ? stage.current?.pan(-120, 0) : move(1)),
      ArrowLeft: () => (zoomedNow ? stage.current?.pan(120, 0) : move(-1)),
      ArrowDown: () => (zoomedNow ? stage.current?.pan(0, -120) : setInfo(true)),
      ArrowUp: () => (zoomedNow ? stage.current?.pan(0, 120) : setInfo(false)),
      PageDown: () => move(1),
      PageUp: () => move(-1),
      Home: () => void goTo(0),
      End: () => void goTo(length - 1),
      " ": () => (playing ? stopPlaying() : play()),
      "+": () => stage.current?.zoomBy(1.4),
      "=": () => stage.current?.zoomBy(1.4),
      "-": () => stage.current?.zoomBy(1 / 1.4),
      "0": () => stage.current?.resetZoom(),
      f: toggleFullscreen,
      i: () => setInfo(!infoShown),
      s: toggleStar,
      e: () => setPanel("edit"),
      p: () => setPanel("portfolio"),
      r: () => turn(event.shiftKey ? -90 : 90),
      Escape: () => {
        if (drawing) setDrawing(false);
        else if (playing) stopPlaying();
        else if (zoomedNow) stage.current?.resetZoom();
        else if (infoShown && narrow) setInfo(false);
        else close();
      },
    };
    const run = actions[event.key] ?? actions[event.key.toLowerCase()];
    if (!run) return;
    event.preventDefault();
    run();
  });

  const overlay = drawing ? (
    <DrawBox
      hint="Draw a box around the face"
      onDrawn={async (box) => {
        setDrawing(false);
        if (!media) return;
        await attempt(async () => {
          const face = await create({ originalId: media.original.id, box });
          facesChanged();
          setEditedFace(face);
        }, "The face was not added");
      }}
    />
  ) : showFaces && faces && !playing ? (
    <FacesLayer faces={faces} onEdit={setEditedFace} onChanged={facesChanged} />
  ) : undefined;

  const place = placeName(media?.place);
  const about = [bagTitle(media?.bag?.name), place].filter(Boolean).join(", ");
  const slide = (item: ViewerItem | undefined) => (item?.accessKey && item.accessKey !== accessKey ? { accessKey: item.accessKey, media: item.media } : undefined);

  return (
    <div ref={root} className={`viewer ${chrome && !drawing ? "" : "bare"} ${infoShown ? "with-info" : ""} ${playing ? "playing" : ""}`} role="dialog" aria-modal="true" aria-label="Photo">
      <div className="viewer-stage">
        <Stage
          ref={stage}
          current={{ accessKey, media }}
          previous={drawing ? undefined : slide(before)}
          next={drawing ? undefined : slide(after)}
          overlay={overlay}
          drift={playing ? seconds + 0.5 : undefined}
          original={fullscreen && !playing}
          frozen={drawing}
          onMove={move}
          onTap={() => (narrow && infoShown ? setInfo(false) : playing ? stopPlaying() : setChrome((shown) => !shown))}
          onDismiss={() => (narrow && infoShown ? setInfo(false) : close())}
          onSwipeUp={() => setInfo(true)}
          onZoomed={setZoomed}
        />
        {!!error && !media && (
          <div className="viewer-error">
            <p>This photo is no longer in the collection.</p>
            <button type="button" className="button" onClick={() => navigate("/", { replace: true })}>
              Back to your photos
            </button>
          </div>
        )}
      </div>

      <header className="viewer-top">
        <IconButton icon="back" label="Close (Esc)" onClick={close} />
        <button type="button" className="viewer-title" onClick={() => setInfo(!infoShown)}>
          <strong>{media ? mediaDate(media) : ""}</strong>
          <span>{about}</span>
        </button>
        <div className="viewer-actions wide-only">
          <IconButton icon="star" label={media?.starred ? "Remove the star (S)" : "Star (S)"} filled={media?.starred} className={media?.starred ? "starred" : ""} onClick={toggleStar} />
          <IconButton icon={inPortfolio ? "inPortfolio" : "addTo"} label={inPortfolio ? "In a portfolio, add to another (P)" : "Add to a portfolio (P)"} className={inPortfolio ? "starred" : ""} onClick={() => setPanel("portfolio")} />
          <IconButton icon="edit" label="Edit (E)" onClick={() => setPanel("edit")} />
          <IconButton icon="rotateLeft" label="Turn left (Shift+R)" className="roomy-only" onClick={() => turn(-90)} />
          <IconButton icon="rotateRight" label="Turn right (R)" className="roomy-only" onClick={() => turn(90)} />
          <IconButton icon="face" label={showFaces ? "Hide the faces" : "Show the faces"} aria-pressed={showFaces} onClick={() => setShowFaces(!showFaces)} />
          <IconButton icon={zoomed ? "zoomOut" : "zoomIn"} label={zoomed ? "Whole photo (0)" : "Zoom (+)"} className="roomy-only" onClick={() => (zoomed ? stage.current?.resetZoom() : stage.current?.zoomBy(2))} />
          <IconButton icon="play" label="Slideshow (Space)" className="roomy-only" onClick={() => setPanel("slideshow")} />
          {canFullscreen && <IconButton icon={fullscreen ? "exitFullscreen" : "fullscreen"} label={fullscreen ? "Leave full screen (F)" : "Full screen (F)"} className="roomy-only" onClick={toggleFullscreen} />}
          <IconButton icon="info" label="Details (I)" aria-pressed={infoShown} onClick={() => setInfo(!infoShown)} />
        </div>
        <IconButton icon="more" label="More" onClick={() => setPanel("menu")} />
      </header>

      <footer className="viewer-bottom narrow-only">
        <button type="button" className={media?.starred ? "starred" : ""} aria-pressed={!!media?.starred} onClick={toggleStar}>
          <Icon name="star" filled={media?.starred} /> Star
        </button>
        <button type="button" className={inPortfolio ? "starred" : ""} aria-label={inPortfolio ? "In a portfolio, add to another" : "Add to a portfolio"} onClick={() => setPanel("portfolio")}>
          <Icon name={inPortfolio ? "inPortfolio" : "addTo"} /> Add to
        </button>
        <button type="button" onClick={() => setPanel("edit")}>
          <Icon name="edit" /> Edit
        </button>
        <button type="button" aria-pressed={showFaces} onClick={() => setShowFaces(!showFaces)}>
          <Icon name="face" /> Faces
        </button>
        <button type="button" onClick={() => setInfo(true)}>
          <Icon name="info" /> Details
        </button>
      </footer>

      {index > 0 && <IconButton icon="left" size={30} label="Previous photo" className="viewer-side previous" onClick={() => move(-1)} />}
      {index < length - 1 && <IconButton icon="right" size={30} label="Next photo" className="viewer-side next" onClick={() => move(1)} />}

      {infoShown && media && (
        <aside className="viewer-info" aria-label="Details">
          <InfoHeader narrow={narrow} onClose={() => setInfo(false)} />
          <InfoPanel
            key={media.accessKey}
            media={media}
            faces={faces}
            onEdit={() => setPanel("edit")}
            onEditFace={setEditedFace}
            onFacesChanged={facesChanged}
            onAddToPortfolio={() => setPanel("portfolio")}
            onAddFace={() => {
              if (narrow) setSheetInfo(false);
              stage.current?.resetZoom();
              setDrawing(true);
            }}
          />
        </aside>
      )}
      {drawing && (
        <button type="button" className="button drawing-cancel" onClick={() => setDrawing(false)}>
          Cancel
        </button>
      )}

      {panel === "menu" && media && (
        <MenuSheet
          title="Photo"
          onClose={() => setPanel(null)}
          items={[
            { icon: "similar", label: "Similar photos", onSelect: () => navigate(`/similar/${accessKey}`) },
            { icon: "photos", label: "Show in Photos", onSelect: () => navigate(`/?photo=${accessKey}`) },
            media.location && { icon: "map", label: "Show on the map", onSelect: () => navigate(`/map?media=${accessKey}&lat=${media.location!.latitude}&lon=${media.location!.longitude}`) },
            { icon: "play", label: "Slideshow", onSelect: () => setPanel("slideshow") },
            { icon: "rotateLeft", label: "Turn left", onSelect: () => turn(-90) },
            { icon: "rotateRight", label: "Turn right", onSelect: () => turn(90) },
            {
              icon: "add",
              label: "Add a face",
              onSelect: () => {
                stage.current?.resetZoom();
                setDrawing(true);
              },
            },
            { icon: "download", label: "Download the original", onSelect: download },
            media.bag && { icon: "bags", label: "Use as the cover of its bag", onSelect: () => void attempt(() => api.setBagCover(media.bag!.id, accessKey), "The cover was not changed", `Cover of ${bagTitle(media.bag!.name)} changed`) },
            { icon: "user", label: "Use as the cover of its owner", onSelect: () => void attempt(() => useAsOwnerCover(media), "The cover was not changed", "Cover of the owner changed") },
            canFullscreen && narrow && { icon: "fullscreen", label: "Full screen", onSelect: toggleFullscreen },
            { icon: "first", label: source?.kind === "timeline" ? "Newest photo" : "First photo", onSelect: () => void goTo(0) },
            { icon: "last", label: source?.kind === "timeline" ? "Oldest photo" : "Last photo", onSelect: () => void goTo(length - 1) },
            { icon: "shuffle", label: "Random photo", onSelect: random },
            { icon: "goto", label: "Go to a photo by its id", onSelect: () => setPanel("goto") },
            { icon: "copy", label: "Copy the id", onSelect: () => void copyText(media.original.id, "Photo id") },
          ]}
        />
      )}
      {panel === "edit" && media && <MediaEditor media={media} onClose={() => setPanel(null)} />}
      {panel === "portfolio" && media && <PortfolioPicker medias={[media]} onClose={() => setPanel(null)} />}
      {panel === "goto" && <GoToPhotoSheet idOnly onClose={() => setPanel(null)} />}
      {panel === "slideshow" && (
        <Sheet
          title="Slideshow"
          size="small"
          onClose={() => setPanel(null)}
          onSubmit={() => {
            setPanel(null);
            play();
          }}
          footer={
            <button type="submit" className="button primary">
              Start
            </button>
          }
        >
          <div className="field">
            <span>Each photo stays</span>
            <Segmented label="Each photo stays" value={String(seconds)} onChange={(value) => setSeconds(Number(value))} options={[5, 10, 20, 30].map((value) => ({ value: String(value), label: `${value} s` }))} />
          </div>
          <div className="field">
            <span>Then comes</span>
            <Segmented
              label="Then comes"
              value={order}
              onChange={setOrder}
              options={
                source?.kind === "timeline"
                  ? [
                      { value: "older", label: "An older one" },
                      { value: "newer", label: "A newer one" },
                      { value: "random", label: "Any" },
                    ]
                  : [
                      { value: "older", label: "The next" },
                      { value: "newer", label: "The previous" },
                      { value: "random", label: "Any" },
                    ]
              }
            />
          </div>
        </Sheet>
      )}
      {editedFace && <FaceEditor face={editedFace} onClose={() => setEditedFace(null)} onChanged={facesChanged} />}
    </div>
  );
}

function InfoHeader({ narrow, onClose }: { narrow: boolean; onClose: () => void }) {
  const start = useRef<number | null>(null);
  return (
    <header
      onPointerDown={(event) => {
        if (!narrow || (event.target as Element).closest("button")) return;
        start.current = event.clientY;
        event.currentTarget.setPointerCapture(event.pointerId);
      }}
      onPointerUp={(event) => {
        if (start.current !== null && event.clientY - start.current > 40) onClose();
        start.current = null;
      }}
    >
      <span className="sheet-handle" />
      <h2>Details</h2>
      <IconButton icon="close" label="Close the details" onClick={onClose} />
    </header>
  );
}
