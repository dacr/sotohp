"use client";

import { useRouter } from "next/navigation";
import { useEffect, useRef, useState } from "react";
import { useAuth } from "../lib/keycloak-auth";
import { mediaTimestamp } from "../lib/media-timestamp";
import { displayRotationDegrees } from "../lib/orientation";
import type { Media, Portfolio } from "../lib/api-client";

// How long a hovered tile keeps its full-size layer after the pointer leaves. The normalized
// image is far heavier than the miniature, and sweeping the pointer across a grid touches dozens
// of tiles in a second; dropping the layer again means a sweep costs one decoded image at a time
// instead of one per tile passed over. Long enough that moving out and back doesn't re-flash.
const HI_RES_LINGER_MS = 1500;

export function MosaicTile({
  media,
  offset,
  highlighted = false,
  portfolios,
}: {
  media: Media;
  offset: number;
  highlighted?: boolean;
  // When given and non-empty, the tile shows a marker naming the portfolios holding this photo.
  portfolios?: Portfolio[];
}) {
  const { api } = useAuth();
  const router = useRouter();
  const [hiLoaded, setHiLoaded] = useState(false);
  const [wantHi, setWantHi] = useState(false);
  const dropTimer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => () => { if (dropTimer.current) clearTimeout(dropTimer.current); }, []);

  function holdHiRes() {
    if (dropTimer.current) {
      clearTimeout(dropTimer.current);
      dropTimer.current = null;
    }
    setWantHi(true);
  }

  function releaseHiRes() {
    if (dropTimer.current) clearTimeout(dropTimer.current);
    dropTimer.current = setTimeout(() => {
      setWantHi(false);
      setHiLoaded(false);
    }, HI_RES_LINGER_MS);
  }

  const deg = displayRotationDegrees(media);
  const ts = mediaTimestamp(media);
  const tooltip = [media.bag ? media.bag.name : "(no bag)", ts ? new Date(ts).toLocaleString() : null].filter(Boolean).join(" · ");

  return (
    <div
      className={`mosaic-tile${highlighted ? " highlighted" : ""}`}
      data-media-key={media.accessKey}
      data-offset={offset}
      style={deg ? ({ "--img-rotate": `${deg}deg` } as React.CSSProperties) : undefined}
      title={tooltip}
      onClick={() => router.push(`/?media=${encodeURIComponent(media.accessKey)}`)}
      onMouseEnter={holdHiRes}
      onMouseLeave={releaseHiRes}
      onTouchStart={holdHiRes}
    >
      <img className="layer-mini" src={api.mediaMiniatureUrl(media.accessKey)} loading="lazy" decoding="async" alt="" />
      {wantHi && (
        <img className={`layer-hi${hiLoaded ? " loaded" : ""}`} src={api.mediaNormalizedUrl(media.accessKey)} loading="lazy" decoding="async" alt="" onLoad={() => setHiLoaded(true)} />
      )}
      {portfolios && portfolios.length > 0 && (
        <span className="mosaic-portfolio-badge" title={`In portfolio${portfolios.length > 1 ? "s" : ""}: ${portfolios.map((p) => p.name).join(", ")}`}>
          ★{portfolios.length > 1 ? ` ${portfolios.length}` : ""}
        </span>
      )}
      <button
        type="button"
        className="mosaic-download-btn"
        title="Download original image"
        onClick={(e) => {
          e.stopPropagation();
          const a = document.createElement("a");
          a.href = api.mediaOriginalUrl(media.accessKey);
          a.download = `sotohp_${media.accessKey}.jpg`;
          document.body.appendChild(a);
          a.click();
          document.body.removeChild(a);
        }}
      >
        ⬇
      </button>
    </div>
  );
}
