"use client";

// Renders a portfolio Asset as a tile image. The backend serves it already cropped to the asset's
// selectedBox and turned as the photo is shown, small, and kept on disk once rendered
// (`/api/portfolio/asset/<originalId>/thumbnail`, see AssetThumbnails.scala) - no lookup, no 1920px
// image, no CSS cropping. Shared by the portfolio list's 4-cell mosaic preview and the detail
// view's asset tiles; `loading="lazy"` keeps the off-screen tiles from loading.
import { useAuth } from "../lib/keycloak-auth";
import type { Asset } from "../lib/api-client";

export function AssetThumb({ asset }: { asset: Asset }) {
  const { api } = useAuth();
  return (
    <img
      src={api.portfolioAssetThumbnailUrl(asset)}
      loading="lazy"
      decoding="async"
      draggable={false}
      style={{ position: "absolute", inset: 0, width: "100%", height: "100%", objectFit: "cover" }}
      alt=""
    />
  );
}
