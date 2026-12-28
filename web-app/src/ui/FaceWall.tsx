// A wall of faces : opened with a tap, or selected to be named, confirmed or ignored together. On a large screen the
// photo of the face under the mouse shows beside the wall.
import { memo, useRef, useState, type ReactNode } from "react";
import type { DetectedFace } from "../lib/api-client";
import { useMedia, useOriginalKey, usePersonNames } from "../lib/data";
import { useFaceActions, useFaceUrl } from "../lib/faces";
import { bagTitle, day, mediaDate, plural } from "../lib/format";
import { displayRotationDegrees } from "../lib/orientation";
import { usePref } from "../lib/prefs";
import { useApi } from "../lib/session";
import { FaceEditor } from "../viewer/FaceEditor";
import { openPhoto, type ViewerItem } from "../viewer/source";
import { useMediaQuery } from "./hooks";
import { Icon } from "./icons";
import { confirmChoice, IconButton, toast } from "./kit";
import { TileCheck } from "./PhotoTile";
import { usePinchSteps, useSelection } from "./selection";
import { VirtualGrid } from "./VirtualGrid";

interface FaceWallProps {
  /** names the list for the viewer and the remembered selection */
  id: string;
  faces: DetectedFace[];
  /** a click selects : the faces wait for a decision */
  deciding?: boolean;
  /** under each face */
  names?: boolean;
}

const suggestionOf = (face: DetectedFace) => (face.identifiedPersonId ? undefined : face.inferredIdentifiedPersonId);

// what was selected on each wall : kept when coming back from a photo
const remembered = new Map<string, ReadonlySet<string>>();
const SIZES = [84, 116, 164];

/** The size of the faces, and how to change it, null at the end of the choices. */
export function useWallSize() {
  const [size, setSize] = usePref("app.faces.size", 1);
  return {
    size,
    larger: size < SIZES.length - 1 ? () => setSize(size + 1) : null,
    smaller: size > 0 ? () => setSize(size - 1) : null,
  };
}

export function WallSizeButtons() {
  const { larger, smaller } = useWallSize();
  return (
    <>
      <IconButton icon="zoomOut" label="Smaller faces" disabled={!smaller} onClick={() => smaller?.()} />
      <IconButton icon="zoomIn" label="Larger faces" disabled={!larger} onClick={() => larger?.()} />
    </>
  );
}

export function FaceWall({ id, faces, deciding, names }: FaceWallProps) {
  const container = useRef<HTMLDivElement>(null);
  const api = useApi();
  const { size, larger, smaller } = useWallSize();
  usePinchSteps(container, (step) => (step > 0 ? larger?.() : smaller?.()));
  const faceUrl = useFaceUrl();
  const nameOf = usePersonNames();
  const actions = useFaceActions();
  const [edited, setEdited] = useState<DetectedFace[] | null>(null);
  const [pointed, setPointed] = useState<DetectedFace | null>(null);
  const roomy = useMediaQuery("(min-width: 1180px) and (hover: hover)");

  async function open(index: number, tile?: HTMLElement | null) {
    // the photos of the wall, each once, in its order
    const seen = new Set<string>();
    const items: ViewerItem[] = [];
    for (const face of faces) if (!seen.has(face.originalId) && seen.add(face.originalId)) items.push({ originalId: face.originalId });
    const originalId = faces[index].originalId;
    const accessKey = await api
      .getState(originalId)
      .then((state) => state.mediaAccessKey)
      .catch(() => undefined);
    if (!accessKey) return toast("The photo of this face is no longer in the collection", { bad: true });
    const place = items.findIndex((item) => item.originalId === originalId);
    items[place] = { originalId, accessKey };
    // the miniature of a face is not the one of its photo : nothing to grow from
    void tile;
    openPhoto({ kind: "list", id: `${id}:photos`, items, index: place }, accessKey);
  }

  const selection = useSelection(container, { keyAt: (index) => faces[index]?.faceId, onOpen: open, always: deciding, initial: remembered.get(id) });
  remembered.set(id, selection.keys);
  const selected = selection.active ? faces.filter((face) => selection.keys.has(face.faceId)) : [];
  const toConfirm = selected.filter((face) => suggestionOf(face));
  const toIgnore = toConfirm.filter((face) => !face.inferredIgnore);
  const toRestore = selected.filter((face) => face.inferredIgnore);

  async function run(change: () => Promise<number>, done: string) {
    selection.clear();
    const failed = await change();
    toast(failed ? `${plural(failed, "face was", "faces were")} not changed` : done, { bad: failed > 0 });
  }

  return (
    <div className={`face-wall ${selection.active || deciding ? "selecting" : ""} ${roomy ? "with-preview" : ""}`}>
      <VirtualGrid containerRef={container} id={id} count={faces.length} minWidth={SIZES[size] ?? SIZES[1]} minColumns={3} gap={8} height={names ? (width) => width + 40 : undefined}>
        {(index, box) => {
          const face = faces[index];
          return (
            <FaceTile
              key={face.faceId}
              face={face}
              index={index}
              url={faceUrl(face)}
              name={names ? (face.identifiedPersonId || face.inferredIdentifiedPersonId ? nameOf(face.identifiedPersonId ?? face.inferredIdentifiedPersonId) : "") : undefined}
              selected={selection.keys.has(face.faceId)}
              left={box.left}
              top={box.top}
              width={box.width}
              height={box.height}
              onPoint={roomy ? setPointed : undefined}
              onOpen={deciding ? open : undefined}
            />
          );
        }}
      </VirtualGrid>
      {roomy && <FacePreview face={(pointed && faces.find((face) => face.faceId === pointed.faceId)) ?? faces[0]} />}
      {selected.length > 0 && (
        <div className="action-bar" role="toolbar" aria-label="Selected faces">
          <IconButton icon="close" label="Stop selecting" onClick={selection.clear} />
          <strong>{plural(selected.length, "face")}</strong>
          {toConfirm.length > 0 && (
            <button type="button" className="button primary" onClick={() => run(() => actions.identify(toConfirm.map((face) => ({ faceId: face.faceId, personId: suggestionOf(face)! }))), `${plural(toConfirm.length, "face")} confirmed`)}>
              <Icon name="check" size={18} /> Confirm
            </button>
          )}
          {toIgnore.length > 0 && (
            <button type="button" className="button" onClick={() => run(() => actions.ignore(toIgnore.map((face) => face.faceId)), `${plural(toIgnore.length, "face")} ignored`)}>
              Ignore
            </button>
          )}
          {toRestore.length > 0 && (
            <button type="button" className="button" onClick={() => run(() => actions.restore(toRestore.map((face) => face.faceId)), `${plural(toRestore.length, "face")} restored`)}>
              Restore
            </button>
          )}
          <button type="button" className="button" onClick={() => setEdited(selected)}>
            {selected.length === 1 ? "Edit" : "Name"}
          </button>
          {selected.length < faces.length && (
            <button type="button" className="button" onClick={() => selection.set(faces.map((face) => face.faceId))}>
              Select all
            </button>
          )}
        </div>
      )}
      {edited && <FaceEditor face={edited[0]} also={edited.slice(1)} onClose={() => setEdited(null)} onChanged={selection.clear} />}
    </div>
  );
}


const FaceTile = memo(function FaceTile({
  face,
  index,
  url,
  name,
  selected,
  left,
  top,
  width,
  height,
  onPoint,
  onOpen,
}: {
  face: DetectedFace;
  index: number;
  url: string;
  name?: string;
  selected: boolean;
  left: number;
  top: number;
  width: number;
  height: number;
  onPoint?: (face: DetectedFace) => void;
  onOpen?: (index: number) => void;
}) {
  const suggested = !!suggestionOf(face);
  const confidence = face.inferredIdentifiedPersonConfidence;
  return (
    <div
      className={`tile face-tile ${selected ? "selected" : ""} ${suggested ? "suggested" : ""} ${face.inferredIgnore ? "ignored" : ""}`}
      data-index={index}
      role="button"
      tabIndex={0}
      aria-pressed={selected}
      title={day(face.timestamp)}
      style={{ transform: `translate(${left}px, ${top}px)`, width, height }}
      onMouseEnter={onPoint && (() => onPoint(face))}
      onFocus={onPoint && (() => onPoint(face))}
      onKeyDown={(event) => {
        if (event.key !== "Enter" && event.key !== " ") return;
        event.preventDefault();
        event.currentTarget.click();
      }}
    >
      <span className="tile-frame" style={{ height: width }}>
        <img className="tile-image" src={url} alt="" draggable={false} loading="lazy" decoding="async" />
        {suggested && confidence !== undefined && <span className="face-confidence">{Math.round(confidence * 100)}%</span>}
        {onOpen && (
          <button
            type="button"
            className="face-open"
            data-own-click
            aria-label="Open the photo"
            title="Open the photo"
            onClick={(event) => {
              event.stopPropagation();
              onOpen(index);
            }}
          >
            <Icon name="photos" size={16} />
          </button>
        )}
      </span>
      <TileCheck />
      {name !== undefined && <span className="face-caption">{name || "Unknown"}</span>}
    </div>
  );
});

/** The whole photo of a face, the face framed. */
function FacePreview({ face }: { face: DetectedFace | undefined }) {
  const api = useApi();
  const nameOf = usePersonNames();
  const { data: accessKey } = useOriginalKey(face?.originalId);
  const { data: media } = useMedia(accessKey ?? undefined);
  const [ratio, setRatio] = useState<{ key: string; value: number } | null>(null);
  if (!face) return <aside className="face-preview" />;
  const rotation = displayRotationDegrees(media);
  const turned = rotation === 90 || rotation === 270;
  const natural = ratio && ratio.key === accessKey ? ratio.value : 1.5;
  const shown = turned ? 1 / natural : natural;
  return (
    <aside className="face-preview" aria-hidden>
      {accessKey && media && (
        <figure style={{ aspectRatio: shown, width: `min(100%, calc(60dvh * ${shown}))` }}>
          <img
            src={api.mediaNormalizedUrl(accessKey)}
            alt=""
            onLoad={(event) => setRatio({ key: accessKey, value: event.currentTarget.naturalWidth / event.currentTarget.naturalHeight })}
            style={turned ? { width: `${100 / shown}%`, height: `${100 * shown}%`, transform: `translate(-50%, -50%) rotate(${rotation}deg)` } : { width: "100%", height: "100%", transform: `translate(-50%, -50%) rotate(${rotation}deg)` }}
          />
          <span style={{ left: `${face.box.x * 100}%`, top: `${face.box.y * 100}%`, width: `${face.box.width * 100}%`, height: `${face.box.height * 100}%` }} />
        </figure>
      )}
      <h3>{face.identifiedPersonId || face.inferredIdentifiedPersonId ? `${nameOf(face.identifiedPersonId ?? face.inferredIdentifiedPersonId)}${face.identifiedPersonId ? "" : "?"}` : "Unknown person"}</h3>
      <p>{media ? mediaDate(media) : day(face.timestamp)}</p>
      <p title={media?.bag?.name}>{bagTitle(media?.bag?.name)}</p>
    </aside>
  );
}

/** Confirms or ignores every face of a wall at once. */
export function DecideAll({ faces }: { faces: DetectedFace[] }): ReactNode {
  const actions = useFaceActions();
  if (faces.length === 0) return null;
  const run = async (question: string, action: string, change: () => Promise<number>, done: string) => {
    if (!(await confirmChoice({ title: question, action }))) return;
    const failed = await change();
    toast(failed ? `${plural(failed, "face was", "faces were")} not changed` : done, { bad: failed > 0 });
  };
  const many = plural(faces.length, "face");
  return (
    <div className="button-row">
      <button type="button" className="button small" onClick={() => run(`Confirm ${many}?`, "Confirm all", () => actions.identify(faces.map((face) => ({ faceId: face.faceId, personId: suggestionOf(face)! }))), `${many} confirmed`)}>
        Confirm all
      </button>
      <button type="button" className="button small" onClick={() => run(`Ignore ${many}?`, "Ignore all", () => actions.ignore(faces.map((face) => face.faceId)), `${many} ignored`)}>
        Ignore all
      </button>
    </div>
  );
}
