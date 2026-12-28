import { useState } from "react";
import type { Media } from "../lib/api-client";
import { useMediaActions } from "../lib/data";
import { downloadOriginals } from "../lib/download";
import { runPooled } from "../lib/faces";
import { count as formatCount, plural } from "../lib/format";
import { useApi } from "../lib/session";
import { IconButton, toast } from "./kit";
import { PortfolioPicker } from "./PortfolioPicker";

/** Takes the place of the top bar while photos are selected. */
export function SelectionBar({ count, medias, onClear }: { count: number; medias: () => Media[]; onClear: () => void }) {
  const api = useApi();
  const { star } = useMediaActions();
  const [adding, setAdding] = useState<Media[] | null>(null);

  async function starAll() {
    const list = medias();
    const starred = list.some((media) => !media.starred);
    const failed = await runPooled(
      list.filter((media) => media.starred !== starred),
      (media) => star(media, starred),
      4
    );
    if (failed.length > 0) toast(`${plural(failed.length, "photo was", "photos were")} not changed`, { bad: true });
    else {
      toast(starred ? "Starred" : "Stars removed");
      onClear();
    }
  }

  return (
    <header className="top-bar selection-bar">
      <div className="top-bar-line">
        <IconButton icon="close" label="Stop selecting" onClick={onClear} />
        <h1 aria-live="polite">{formatCount(count)} selected</h1>
        <div className="top-bar-actions">
          <IconButton icon="star" label="Star, or remove the stars" onClick={starAll} />
          <IconButton icon="addTo" label="Add to a portfolio" onClick={() => setAdding(medias())} />
          <IconButton icon="download" label="Download the originals" onClick={() => void downloadOriginals(api, medias())} />
        </div>
      </div>
      {adding && <PortfolioPicker medias={adding} onClose={() => setAdding(null)} onAdded={onClear} />}
    </header>
  );
}
