// Every place a photo was taken. The photos of the part of the map in sight are listed beside it on a large screen, in
// a strip below it on a phone.
import L from "leaflet";
import Supercluster, { type PointFeature } from "supercluster";
import { useEffect, useMemo, useRef, useState } from "react";
import { compareAccessKeys } from "../lib/access-key";
import { useMedia, usePortfoliosByOriginal } from "../lib/data";
import { bagTitle, count, mediaDate, placeName } from "../lib/format";
import { loadLocations, type PhotoPlace } from "../lib/locations";
import { readPref, writePref } from "../lib/prefs";
import { replaceQuery, useRoute } from "../lib/router";
import { useApi } from "../lib/session";
import { useMediaQuery } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { IconButton } from "../ui/kit";
import { createMap } from "../ui/map";
import { PhotoImage } from "../ui/PhotoTile";
import { TopBar } from "../ui/Shell";
import { openPhoto } from "../viewer/source";

const VIEW = "app.map.view";
const FOCUS_ZOOM = 16;
const LIST_STEP = 120;

interface View {
  latitude: number;
  longitude: number;
  zoom: number;
}

type Point = PointFeature<{ place: PhotoPlace }>;

export function MapScreen() {
  const api = useApi();
  const { query } = useRoute();
  const element = useRef<HTMLDivElement>(null);
  const map = useRef<L.Map | null>(null);
  const pins = useRef(new Map<string, L.Marker>());
  const [places, setPlaces] = useState<PhotoPlace[]>([]);
  const [reading, setReading] = useState(true);
  const [failed, setFailed] = useState(false);
  const [chosen, setChosen] = useState<PhotoPlace | null>(null);
  const [inSight, setInSight] = useState<PhotoPlace[]>([]);
  const [listed, setListed] = useState(LIST_STEP);
  const [open, setOpen] = useState(false);
  const beside = useMediaQuery("(min-width: 1000px)");

  const load = (force: boolean) => {
    setFailed(false);
    setReading(true);
    loadLocations(
      api,
      (next, more) => {
        setPlaces(next);
        setReading(more);
      },
      force
    ).catch(() => {
      setReading(false);
      setFailed(true);
    });
  };
  useEffect(() => {
    load(false);
  }, [api]);

  // newest first, as everywhere
  const sorted = useMemo(() => [...places].sort((a, b) => compareAccessKeys(a.accessKey, b.accessKey)), [places]);
  const index = useMemo(() => {
    const points = sorted.map((place): Point => ({ type: "Feature", properties: { place }, geometry: { type: "Point", coordinates: [place.longitude, place.latitude] } }));
    return new Supercluster<{ place: PhotoPlace }>({ radius: 64, maxZoom: 18, minPoints: 2 }).load(points);
  }, [sorted]);

  useEffect(() => {
    const created = createMap(element.current!, { minZoom: 2 });
    const kept = readPref<View | null>(VIEW, null);
    created.setView(kept ? [kept.latitude, kept.longitude] : [46.5, 2.5], kept?.zoom ?? 5);
    map.current = created;
    created.on("click", () => setChosen(null));
    const observer = new ResizeObserver(() => created.invalidateSize({ pan: false }));
    observer.observe(element.current!);
    return () => {
      observer.disconnect();
      created.remove();
      map.current = null;
      pins.current.clear();
    };
  }, []);

  // -- the pins, only the ones in sight, kept from one move to the next ------------------------------------------------
  const chosenKey = chosen?.accessKey;
  useEffect(() => {
    const shown = map.current!;
    const draw = () => {
      const zoom = Math.round(shown.getZoom());
      const bounds = shown.getBounds();
      const wide = bounds.pad(0.15);
      const box: [number, number, number, number] = [Math.max(-180, wide.getWest()), Math.max(-85, wide.getSouth()), Math.min(180, wide.getEast()), Math.min(85, wide.getNorth())];
      const wanted = new Map<string, () => L.Marker>();
      for (const feature of index.getClusters(box, zoom)) {
        const [longitude, latitude] = feature.geometry.coordinates;
        const at: L.LatLngTuple = [latitude, longitude];
        if ("cluster" in feature.properties && feature.properties.cluster) {
          const { cluster_id: id, point_count: size } = feature.properties;
          wanted.set(`${id}:${size}`, () => {
            const cover = index.getLeaves(id, 1)[0].properties.place;
            return L.marker(at, { icon: pin(api.mediaMiniatureUrl(cover.accessKey), cover, size), keyboard: true, title: `${count(size)} photos` }).on("click", () => {
              const next = index.getClusterExpansionZoom(id);
              if (next <= 18) shown.setView(at, Math.max(next, shown.getZoom() + 1));
              else {
                // all taken at the same place : they are in the list
                shown.setView(at, 19);
                setOpen(true);
              }
            });
          });
        } else {
          const { place } = feature.properties as { place: PhotoPlace };
          const active = place.accessKey === chosenKey;
          wanted.set(`${place.accessKey}:${active}`, () => L.marker(at, { icon: pin(api.mediaMiniatureUrl(place.accessKey), place, 1, active), keyboard: true, zIndexOffset: active ? 1000 : 0 }).on("click", () => setChosen(place)));
        }
      }
      for (const [key, marker] of pins.current)
        if (!wanted.has(key)) {
          marker.remove();
          pins.current.delete(key);
        }
      for (const [key, make] of wanted) if (!pins.current.has(key)) pins.current.set(key, make().addTo(shown));

      const center = shown.getCenter().wrap();
      writePref(VIEW, { latitude: center.lat, longitude: center.lng, zoom: shown.getZoom() } satisfies View);
      const [west, south, east, north] = [bounds.getWest(), bounds.getSouth(), bounds.getEast(), bounds.getNorth()];
      setInSight(sorted.filter((place) => place.longitude >= west && place.longitude <= east && place.latitude >= south && place.latitude <= north));
      setListed(LIST_STEP);
    };
    for (const marker of pins.current.values()) marker.remove();
    pins.current.clear();
    draw();
    shown.on("moveend", draw);
    return () => void shown.off("moveend", draw);
  }, [index, sorted, api, chosenKey]);

  // -- a photo asked for in the address ------------------------------------------------------------------------------------
  const focus = query.get("media");
  const latitude = Number(query.get("lat") ?? NaN);
  const longitude = Number(query.get("lon") ?? NaN);
  useEffect(() => {
    if (!focus) return;
    if (Number.isFinite(latitude) && Number.isFinite(longitude)) {
      map.current!.setView([latitude, longitude], FOCUS_ZOOM);
      setChosen({ accessKey: focus, latitude, longitude, starred: false, rotation: 0 });
    } else {
      const place = sorted.find((candidate) => candidate.accessKey === focus);
      if (!place) {
        if (!reading) replaceQuery({ media: undefined, lat: undefined, lon: undefined });
        return;
      }
      map.current!.setView([place.latitude, place.longitude], FOCUS_ZOOM);
      setChosen(place);
    }
    replaceQuery({ media: undefined, lat: undefined, lon: undefined });
  }, [focus, latitude, longitude, sorted, reading]);

  // as many as anyone leafs through from the map
  const openFrom = (place: PhotoPlace, tile?: HTMLElement) => {
    const found = inSight.findIndex((candidate) => candidate.accessKey === place.accessKey);
    const first = Math.max(0, found - 1000);
    const items = found < 0 ? [{ accessKey: place.accessKey }] : inSight.slice(first, found + 1000).map(({ accessKey }) => ({ accessKey }));
    openPhoto({ kind: "list", id: "map", items, index: Math.max(0, found - first) }, place.accessKey, tile);
  };

  const list = (
    <ul className="map-photos">
      {inSight.slice(0, listed).map((place) => (
        <li key={place.accessKey}>
          <button type="button" className={place.accessKey === chosenKey ? "selected" : ""} aria-label="Open this photo" onClick={(event) => openFrom(place, event.currentTarget)}>
            <img src={api.mediaMiniatureUrl(place.accessKey)} alt="" loading="lazy" decoding="async" draggable={false} style={place.rotation ? { transform: `rotate(${place.rotation}deg)` } : undefined} />
          </button>
        </li>
      ))}
      {inSight.length > listed && (
        <li className="more">
          <button type="button" className="button" onClick={() => setListed(listed + LIST_STEP)}>
            Show more
          </button>
        </li>
      )}
    </ul>
  );

  return (
    <div className={`map-screen ${beside ? "beside" : ""} ${open ? "open" : ""}`}>
      <TopBar
        title="Map"
        subtitle={failed ? "The places could not be read" : reading ? `Reading the places, ${count(places.length)} so far` : `${count(places.length)} photos with a place`}
        actions={<IconButton icon="refresh" label="Read the places again" disabled={reading} onClick={() => load(true)} />}
      />
      <div className="map-body">
        <div ref={element} className="map" />
        {reading && <progress className="thin" aria-label="Reading the places" />}
        {chosen && <PlaceCard place={chosen} onOpen={(tile) => openFrom(chosen, tile)} onClose={() => setChosen(null)} />}
      </div>
      <aside className="map-list" aria-label="Photos in sight">
        <button type="button" className="map-list-title" aria-expanded={beside || open} onClick={() => setOpen(!open)}>
          <strong>{inSight.length === 0 ? "No photo here" : `${count(inSight.length)} ${inSight.length === 1 ? "photo" : "photos"} here`}</strong>
          {!beside && inSight.length > 0 && <Icon name="down" size={20} style={{ rotate: open ? "0deg" : "180deg" }} />}
        </button>
        {inSight.length > 0 && list}
      </aside>
    </div>
  );
}

/** A round pin showing its photo, golden around the starred ones, the number of photos beside the ones that gather many. */
function pin(url: string, place: PhotoPlace, size: number, active = false): L.DivIcon {
  const side = size > 1000 ? 64 : size > 50 ? 56 : active ? 60 : 46;
  const image = document.createElement("div");
  image.className = "photo-pin-image";
  image.style.backgroundImage = `url("${url}")`;
  if (place.rotation) image.style.transform = `rotate(${place.rotation}deg)`;
  const html = document.createElement("div");
  html.className = `photo-pin ${size === 1 && place.starred ? "starred" : ""} ${active ? "active" : ""}`;
  html.append(image);
  if (size > 1) {
    const badge = document.createElement("span");
    badge.textContent = size >= 10_000 ? `${Math.round(size / 1000)}k` : count(size);
    html.append(badge);
  }
  return L.divIcon({ className: "", iconSize: [side, side], html });
}

function PlaceCard({ place, onOpen, onClose }: { place: PhotoPlace; onOpen: (tile: HTMLElement) => void; onClose: () => void }) {
  const { data: media } = useMedia(place.accessKey);
  const portfolios = usePortfoliosByOriginal();
  return (
    <div className="place-card">
      <button type="button" onClick={(event) => onOpen(event.currentTarget)}>
        <span className="tile-frame">
          <PhotoImage key={place.accessKey} accessKey={place.accessKey} size={130} rotation={place.rotation} eager />
        </span>
        <span>
          <strong>{media ? mediaDate(media) : ""}</strong>
          {media?.bag?.name && <span>{bagTitle(media.bag.name)}</span>}
          <span>{placeName(media?.place)}</span>
        </span>
        <span className="place-marks starred">
          {media && portfolios.has(media.original.id) && <Icon name="inPortfolio" size={18} aria-hidden={false} aria-label="In a portfolio" />}
          {media?.starred && <Icon name="star" size={18} filled aria-hidden={false} aria-label="Starred" />}
        </span>
      </button>
      <IconButton icon="close" size={20} label="Close" onClick={onClose} />
    </div>
  );
}
