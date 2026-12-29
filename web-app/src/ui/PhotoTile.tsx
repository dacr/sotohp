import { memo, useEffect, useState, type CSSProperties } from "react";
import type { Media } from "../lib/api-client";
import { bagTitle, mediaDate } from "../lib/format";
import { displayRotationDegrees } from "../lib/orientation";
import { href } from "../lib/router";
import { useApi } from "../lib/session";
import { Icon } from "./icons";
import { whenStill } from "./still";

/**
 * A photo filling its box : its miniature first, at once most of the time, then a sharp image when the box has more
 * pixels than the miniature and the page stands still.
 */
export const PhotoImage = memo(function PhotoImage({ accessKey, size, rotation = 0, eager }: { accessKey: string; size: number; rotation?: number; eager?: boolean }) {
  const api = useApi();
  const wantsSharp = size * Math.min(3, window.devicePixelRatio || 1) > 190;
  const [sharp, setSharp] = useState(false);
  const [loaded, setLoaded] = useState(false);
  useEffect(() => {
    if (!wantsSharp) return;
    return whenStill(() => setSharp(true));
  }, [wantsSharp, accessKey]);
  const style: CSSProperties | undefined = rotation ? { transform: `rotate(${rotation}deg)` } : undefined;
  return (
    <>
      <img className="tile-image" src={api.mediaMiniatureUrl(accessKey)} alt="" draggable={false} decoding="async" loading={eager ? "eager" : undefined} style={style} />
      {sharp && (
        <img className={`tile-image tile-sharp ${loaded ? "loaded" : ""}`} src={api.mediaTileUrl(accessKey)} alt="" draggable={false} decoding="async" style={style} onLoad={() => setLoaded(true)} onError={() => setSharp(false)} />
      )}
    </>
  );
});

interface PhotoTileProps {
  media: Media;
  /** its place in the grid, read back by the gestures */
  index: number;
  size: number;
  /** its place in a grid laid out by hand */
  x: number;
  y: number;
  height?: number;
  selected?: boolean;
  highlighted?: boolean;
  /** held by a portfolio at least */
  inPortfolio?: boolean;
}

export const PhotoTile = memo(function PhotoTile({ media, index, size, x, y, height = size, selected, highlighted, inPortfolio }: PhotoTileProps) {
  const small = size < 90;
  const label = [mediaDate(media), bagTitle(media.bag?.name), media.starred && "starred", inPortfolio && "in a portfolio"].filter(Boolean).join(", ");
  return (
    <a
      className={`tile ${selected ? "selected" : ""} ${highlighted ? "highlighted" : ""}`}
      href={href(`/photo/${media.accessKey}`)}
      data-index={index}
      style={{ transform: `translate(${x}px, ${y}px)`, width: size, height }}
      aria-label={label}
      title={label}
      draggable={false}
    >
      <span className="tile-frame">
        <PhotoImage key={media.accessKey} accessKey={media.accessKey} size={size} rotation={displayRotationDegrees(media)} />
        {media.starred && (
          <span className="tile-star">
            <Icon name="star" size={small ? 12 : 18} filled />
          </span>
        )}
        {media.original.kind === 1 && (
          <span className="tile-kind">
            <Icon name="play" size={small ? 14 : 20} filled />
          </span>
        )}
        {inPortfolio && (
          <span className="tile-portfolio">
            <Icon name="inPortfolio" size={small ? 12 : 18} />
          </span>
        )}
      </span>
      {!small && <TileCheck />}
    </a>
  );
});

/** The round box a mouse shows when over a tile, always there while selecting. */
export function TileCheck() {
  return (
    <span className="tile-check" data-check>
      <Icon name="check" size={16} strokeWidth={2.6} />
    </span>
  );
}
