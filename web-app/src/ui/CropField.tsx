// The part of a photo a portfolio shows : a frame moved and resized with a finger or the mouse, over the photo as it is
// displayed. The server stores it in the image before the user turned it.
import { useRef, useState, type PointerEvent } from "react";
import type { BoundingBox, Media } from "../lib/api-client";
import { dragBox, turnBox } from "../lib/box";
import { displayRotationDegrees } from "../lib/orientation";
import { useApi } from "../lib/session";
import { DrawBox } from "../viewer/FacesLayer";

const HANDLES = ["nw", "n", "ne", "e", "se", "s", "sw", "w"];

export function CropField({ media, value, onChange }: { media: Media; value: BoundingBox | null; onChange: (box: BoundingBox | null) => void }) {
  const api = useApi();
  const area = useRef<HTMLDivElement>(null);
  const drag = useRef<{ handle: string; x: number; y: number; box: BoundingBox } | null>(null);
  const [ratio, setRatio] = useState(1.5);
  const [drawing, setDrawing] = useState(false);
  const rotation = displayRotationDegrees(media);
  const turned = rotation === 90 || rotation === 270;
  const shownRatio = turned ? 1 / ratio : ratio;
  const box = value && turnBox(value, rotation);
  const change = (next: BoundingBox) => onChange(turnBox(next, 360 - rotation));

  const onDown = (event: PointerEvent<HTMLElement>) => {
    const handle = (event.target as HTMLElement).dataset.handle;
    if (!handle || !box) return;
    event.preventDefault();
    event.currentTarget.setPointerCapture(event.pointerId);
    drag.current = { handle, x: event.clientX, y: event.clientY, box };
  };
  const onMove = (event: PointerEvent) => {
    if (!drag.current) return;
    const size = area.current!.getBoundingClientRect();
    change(dragBox(drag.current.box, drag.current.handle, (event.clientX - drag.current.x) / size.width, (event.clientY - drag.current.y) / size.height));
  };
  const onUp = () => (drag.current = null);

  return (
    <div className="field crop-field">
      <span>Part shown</span>
      <div ref={area} className="crop-area" style={{ aspectRatio: shownRatio, width: `min(100%, calc(52dvh * ${shownRatio}))` }}>
        <img
          src={api.mediaNormalizedUrl(media.accessKey)}
          alt=""
          draggable={false}
          onLoad={(event) => setRatio(event.currentTarget.naturalWidth / event.currentTarget.naturalHeight)}
          style={{ width: turned ? `${100 / shownRatio}%` : "100%", height: turned ? `${100 * shownRatio}%` : "100%", transform: `translate(-50%, -50%) rotate(${rotation}deg)` }}
        />
        {box && !drawing && (
          <div className="crop-box" data-handle="move" style={{ left: `${box.x * 100}%`, top: `${box.y * 100}%`, width: `${box.width * 100}%`, height: `${box.height * 100}%` }} onPointerDown={onDown} onPointerMove={onMove} onPointerUp={onUp} onPointerCancel={onUp}>
            {HANDLES.map((handle) => (
              <span key={handle} data-handle={handle} className={`crop-handle ${handle}`} />
            ))}
          </div>
        )}
        {drawing && (
          <DrawBox
            hint="Draw a frame around what to show"
            onDrawn={(drawn) => {
              change(drawn);
              setDrawing(false);
            }}
          />
        )}
      </div>
      <div className="button-row">
        {!box && !drawing && (
          <button type="button" className="button small" onClick={() => change({ x: 0.1, y: 0.1, width: 0.8, height: 0.8 })}>
            Crop
          </button>
        )}
        <button type="button" className="button small" onClick={() => setDrawing(!drawing)}>
          {drawing ? "Cancel drawing" : "Draw a frame"}
        </button>
        {box && !drawing && (
          <button type="button" className="button small" onClick={() => onChange(null)}>
            Show the whole photo
          </button>
        )}
      </div>
    </div>
  );
}
