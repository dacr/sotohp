import type { Asset } from "../lib/api-client";
import { useOriginalKey } from "../lib/data";
import { useApi } from "../lib/session";
import { PhotoImage } from "./PhotoTile";
import { Icon, type IconName } from "./icons";

/** The photo of an original (the cover of a bag, of an owner), an icon when it has none. */
export function OriginalImage({ originalId, size, icon }: { originalId: string | undefined; size: number; icon: IconName }) {
  const { data: accessKey } = useOriginalKey(originalId);
  return (
    <span className="tile-frame">
      {accessKey ? <PhotoImage key={accessKey} accessKey={accessKey} size={size} /> : <Icon name={icon} size={Math.min(40, size / 2)} />}
    </span>
  );
}

/** A photo of a portfolio, cut and turned by the server. */
export function AssetImage({ asset }: { asset: Asset }) {
  const api = useApi();
  return <img className="tile-image" src={api.portfolioAssetThumbnailUrl(asset)} alt="" loading="lazy" decoding="async" draggable={false} />;
}
