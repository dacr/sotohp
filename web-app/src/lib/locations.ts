// Where the photos were taken : some 110 000 places, about 20 MB as the server streams them. Kept on this device in a
// compact form, so that the map opens at once ; read again in the background once something changed.
import type { ApiClient, MediaLocation } from "./api-client";
import { readPref, writePref } from "./prefs";

export interface PhotoPlace {
  accessKey: string;
  latitude: number;
  longitude: number;
  starred: boolean;
  /** degrees left to turn the miniature, 0 most of the time */
  rotation: number;
}

type Row = [accessKey: string, latitude: number, longitude: number, starred: 0 | 1, rotation: number];

const CACHE = "sotohp-locations-1";
const ENTRY = "/app/locations.json"; // a name in the cache, no address : unchanged since the app was under /app
const READ_AT = "app.locationsReadAt";
const FRESH_FOR = 6 * 3600 * 1000;

let places: PhotoPlace[] | null = null;
let reading: Promise<PhotoPlace[]> | null = null;

/** Something changed : the places shown stay, they are read again the next time the map opens. */
export function forgetLocations() {
  if (readPref(READ_AT, 0) !== 0) writePref(READ_AT, 0);
}

async function openCache(): Promise<Cache | null> {
  try {
    return await caches.open(CACHE); // absent on a plain http address
  } catch {
    return null;
  }
}

const toPlace = ([accessKey, latitude, longitude, starred, rotation]: Row): PhotoPlace => ({ accessKey, latitude, longitude, starred: starred === 1, rotation });

async function restore(): Promise<boolean> {
  const kept = await openCache().then((cache) => cache?.match(ENTRY));
  if (!kept) return false;
  try {
    places = ((await kept.json()) as Row[]).map(toPlace);
    return true;
  } catch {
    return false;
  }
}

async function store(list: PhotoPlace[]) {
  const cache = await openCache();
  const rows: Row[] = list.map((place) => [place.accessKey, place.latitude, place.longitude, place.starred ? 1 : 0, place.rotation]);
  await cache?.put(ENTRY, new Response(JSON.stringify(rows))).catch(() => {});
}

/**
 * The places, in one or more times : first the ones kept on this device, then the ones just read. Without any kept,
 * the reading is followed as it goes. `force` reads them again whatever their age.
 */
export async function loadLocations(api: ApiClient, onPlaces: (places: PhotoPlace[], reading: boolean) => void, force = false): Promise<void> {
  if (!places) await restore();
  const stale = force || !places || Date.now() - readPref(READ_AT, 0) > FRESH_FOR;
  if (places) onPlaces(places, stale);
  if (!stale) return;
  if (!reading) {
    const first = !places;
    const list: PhotoPlace[] = [];
    let shown = 0;
    reading = api
      .mediasLocations((location: MediaLocation) => {
        list.push({ accessKey: location.accessKey, latitude: location.latitude, longitude: location.longitude, starred: location.starred, rotation: location.displayRotation ?? 0 });
        if (first && list.length >= shown * 2 + 2000) {
          shown = list.length;
          onPlaces(list.slice(), true);
        }
      })
      .then(() => {
        places = list;
        writePref(READ_AT, Date.now());
        void store(list);
        return list;
      })
      .finally(() => (reading = null));
  }
  onPlaces(await reading, false);
}
