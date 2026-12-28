// A list of photos as tiles filling the width of the window : search results, similar photos, a cluster.
import { useCallback, useRef, type ReactNode } from "react";
import type { Media } from "../lib/api-client";
import { usePortfoliosByOriginal } from "../lib/data";
import { usePref } from "../lib/prefs";
import { USUAL_DENSITY, densitiesFor } from "../lib/timeline-geometry";
import { openPhoto } from "../viewer/source";
import { useNarrow, useShort } from "./hooks";
import { Icon } from "./icons";
import { IconButton } from "./kit";
import { PhotoTile } from "./PhotoTile";
import { SelectionBar } from "./SelectionBar";
import { usePinchSteps, useSelection } from "./selection";
import { VirtualGrid } from "./VirtualGrid";

const SMALLEST = densitiesFor(390).length - 1;

const IN_PORTFOLIO = (
  <span className="tile-portfolio">
    <Icon name="portfolios" size={16} />
  </span>
);

export function PhotoList({ id, medias, header }: { id: string; medias: Media[]; header: (sizeButtons: ReactNode) => ReactNode }) {
  const container = useRef<HTMLDivElement>(null);
  const narrow = useNarrow();
  const short = useShort();
  // the same size as in Photos
  const [level, setLevel] = usePref("app.photos.density", USUAL_DENSITY);
  const step = (change: 1 | -1) => setLevel(Math.min(SMALLEST, Math.max(0, level - change)));
  const columns = useCallback((width: number) => densitiesFor(width, short)[Math.min(SMALLEST, level)].columns, [short, level]);
  const portfolios = usePortfoliosByOriginal();

  const selection = useSelection(container, {
    keyAt: (index) => medias[index]?.accessKey,
    onOpen: (index, tile) => openPhoto({ kind: "list", id, items: medias.map((media) => ({ accessKey: media.accessKey, media })), index }, medias[index].accessKey, tile),
  });
  usePinchSteps(container, step);

  return (
    <div className={`photo-list ${selection.active ? "selecting" : ""}`}>
      {selection.active ? (
        <SelectionBar count={selection.keys.size} medias={() => medias.filter((media) => selection.keys.has(media.accessKey))} onClear={selection.clear} />
      ) : (
        header(
          <>
            <IconButton icon="zoomOut" label="Smaller tiles" className="wide-only" disabled={level === SMALLEST} onClick={() => step(-1)} />
            <IconButton icon="zoomIn" label="Larger tiles" className="wide-only" disabled={level === 0} onClick={() => step(1)} />
          </>
        )
      )}
      <VirtualGrid containerRef={container} id={id} count={medias.length} columns={columns} gap={narrow ? 2 : 4}>
        {(index, box) => {
          const media = medias[index];
          return (
            <PhotoTile
              key={media.accessKey}
              media={media}
              index={index}
              size={box.width}
              x={box.left}
              y={box.top}
              selected={selection.keys.has(media.accessKey)}
              badge={portfolios.has(media.original.id) ? IN_PORTFOLIO : undefined}
            />
          );
        }}
      </VirtualGrid>
    </div>
  );
}
