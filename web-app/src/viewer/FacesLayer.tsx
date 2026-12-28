// The faces over the photo : who they are, the suggestions to confirm with a tap, and a new one drawn with a finger.
import { useLayoutEffect, useRef, useState, type PointerEvent, type RefObject } from "react";
import type { BoundingBox, DetectedFace } from "../lib/api-client";
import { usePersonNames } from "../lib/data";
import { useFaceActions } from "../lib/faces";
import { Icon } from "../ui/icons";
import { toast } from "../ui/kit";

const percent = (value: number) => `${value * 100}%`;
const frame = (box: BoundingBox) => ({ left: percent(box.x), top: percent(box.y), width: percent(box.width), height: percent(box.height) });

const overlap = (a: DOMRect, b: DOMRect) => a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom;

/** On a photo of a group the names would hide each other and the faces : only the ones that fit, more of them as it is zoomed. */
function useFittingNames(layer: RefObject<HTMLDivElement | null>, faces: DetectedFace[]) {
  useLayoutEffect(() => {
    const element = layer.current!;
    const arrange = () => {
      const boxes = [...element.querySelectorAll<HTMLElement>(".face-box")].map((box) => ({ name: box.querySelector<HTMLElement>(".face-name"), face: box.getBoundingClientRect() }));
      const shown: DOMRect[] = [];
      for (const { name, face } of boxes) {
        if (!name) continue;
        const place = name.getBoundingClientRect();
        const hides = boxes.some((other) => other.face !== face && overlap(place, new DOMRect(other.face.x + other.face.width / 2, other.face.y + other.face.height / 2, 1, 1)));
        const fits = !hides && !shown.some((other) => overlap(place, other));
        name.classList.toggle("crowded", !fits);
        if (fits) shown.push(place);
      }
    };
    arrange();
    // the zoom is written on the photo around, once settled the names are arranged again
    let timer: ReturnType<typeof setTimeout>;
    const later = () => {
      clearTimeout(timer);
      timer = setTimeout(arrange, 240);
    };
    const zoom = new MutationObserver(later);
    const photo = element.closest(".photo-box");
    if (photo) zoom.observe(photo, { attributes: true, attributeFilter: ["style"] });
    const size = new ResizeObserver(later);
    size.observe(element);
    return () => {
      clearTimeout(timer);
      zoom.disconnect();
      size.disconnect();
    };
  }, [layer, faces]);
}

export function FacesLayer({ faces, onEdit, onChanged }: { faces: DetectedFace[]; onEdit: (face: DetectedFace) => void; onChanged: () => void }) {
  const nameOf = usePersonNames();
  const actions = useFaceActions();
  const layer = useRef<HTMLDivElement>(null);
  useFittingNames(layer, faces);
  return (
    <div ref={layer} className="faces-layer">
      {faces.map((face) => {
        const suggestion = !face.identifiedPersonId && !face.inferredIgnore ? face.inferredIdentifiedPersonId : undefined;
        return (
          <div key={face.faceId} className={`face-box ${face.identifiedPersonId ? "identified" : suggestion ? "suggested" : ""}`} style={frame(face.box)}>
            <button type="button" className="face-hit" aria-label={face.identifiedPersonId ? nameOf(face.identifiedPersonId) : "Unknown face"} onClick={() => onEdit(face)} />
            {(face.identifiedPersonId || suggestion) && (
              <button
                type="button"
                className="face-name"
                title={suggestion ? "Confirm" : "Change"}
                onClick={async () => {
                  if (!suggestion) return onEdit(face);
                  const failed = await actions.identify([{ faceId: face.faceId, personId: suggestion }]);
                  toast(failed ? "The face was not confirmed" : `${nameOf(suggestion)} confirmed`, { bad: failed > 0 });
                  onChanged();
                }}
              >
                {suggestion && <Icon name="check" size={14} strokeWidth={2.6} />}
                {nameOf(face.identifiedPersonId ?? suggestion)}
                {suggestion && "?"}
              </button>
            )}
          </div>
        );
      })}
    </div>
  );
}

/** Draws a box over what it covers, in fractions of it. */
export function DrawBox({ onDrawn, hint }: { onDrawn: (box: BoundingBox) => void; hint: string }) {
  const [box, setShownBox] = useState<BoundingBox | null>(null);
  // the finger may be lifted before its last moves are shown
  const drawn = useRef<BoundingBox | null>(null);
  const setBox = (next: BoundingBox | null) => {
    drawn.current = next;
    setShownBox(next);
  };
  const start = useRef<{ x: number; y: number } | null>(null);
  const at = (event: PointerEvent<HTMLDivElement>) => {
    const area = event.currentTarget.getBoundingClientRect();
    const inside = (value: number) => Math.min(1, Math.max(0, value));
    return { x: inside((event.clientX - area.left) / area.width), y: inside((event.clientY - area.top) / area.height) };
  };
  return (
    <div
      className="draw-box"
      data-own-gesture
      onPointerDown={(event) => {
        if (!event.isPrimary) return;
        event.currentTarget.setPointerCapture(event.pointerId);
        start.current = at(event);
        setBox(null);
      }}
      onPointerMove={(event) => {
        if (!start.current) return;
        const point = at(event);
        setBox({ x: Math.min(point.x, start.current.x), y: Math.min(point.y, start.current.y), width: Math.abs(point.x - start.current.x), height: Math.abs(point.y - start.current.y) });
      }}
      onPointerUp={() => {
        start.current = null;
        // a tap, not a box
        const last = drawn.current;
        setBox(null);
        if (last && last.width > 0.008 && last.height > 0.008) onDrawn(last);
      }}
      onPointerCancel={() => {
        start.current = null;
        setBox(null);
      }}
    >
      {box ? <span style={frame(box)} /> : <p>{hint}</p>}
    </div>
  );
}
