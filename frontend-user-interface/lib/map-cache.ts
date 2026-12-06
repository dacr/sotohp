import type { MediaLocation } from "./api-client";

// The map tab's marker data (potentially thousands of NDJSON-streamed rows) is expensive to
// re-fetch, but the page itself unmounts and remounts on every navigation away and back — a plain
// per-component effect would re-stream the whole thing every single visit. Cache it here, at
// module scope, so a revisit reuses what's already in memory instead of hitting the network
// again. Invalidated (not incrementally updated) by LiveEventsProvider on "media"/"bag"/"sync"
// events — simpler and safer than trying to patch one row in place, at the cost of one extra
// refetch the next time the map is actually opened after something changed.
let cache: MediaLocation[] | null = null;

export function getCachedMapLocations(): MediaLocation[] | null {
  return cache;
}

export function setCachedMapLocations(locations: MediaLocation[]): void {
  cache = locations;
}

export function clearMapCache(): void {
  cache = null;
}

// Last center/zoom the user left the map tab at, so coming back shows the same place instead of
// the world view. sessionStorage (like the other tabs' remembered filters) rather than module
// scope so it also survives a page reload within the session.
export type MapView = { lat: number; lon: number; zoom: number };

const VIEW_KEY = "mapTab.view";

export function getSavedMapView(): MapView | null {
  try {
    const raw = sessionStorage.getItem(VIEW_KEY);
    if (!raw) return null;
    const v = JSON.parse(raw) as Partial<MapView>;
    if (![v.lat, v.lon, v.zoom].every((n) => typeof n === "number" && Number.isFinite(n))) return null;
    return v as MapView;
  } catch {
    return null;
  }
}

export function saveMapView(view: MapView): void {
  try {
    sessionStorage.setItem(VIEW_KEY, JSON.stringify(view));
  } catch {
    // storage unavailable (private mode, quota) - just don't remember the view
  }
}
