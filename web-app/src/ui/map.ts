// What the maps share : the OpenStreetMap tiles and the pin, drawn here rather than fetched from a CDN.
import L from "leaflet";
import "leaflet/dist/leaflet.css";
import type { Location } from "../lib/api-client";
import { readPref, writePref } from "../lib/prefs";

export function createMap(element: HTMLElement, options: L.MapOptions = {}): L.Map {
  const map = L.map(element, { zoomControl: false, attributionControl: true, worldCopyJump: true, ...options });
  L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", { maxZoom: 19, attribution: "© OpenStreetMap contributors" }).addTo(map);
  if (window.matchMedia("(pointer: fine)").matches) L.control.zoom({ position: "bottomright" }).addTo(map);
  return map;
}

export const pinIcon = () =>
  L.divIcon({
    className: "map-pin",
    iconSize: [36, 46],
    iconAnchor: [18, 44],
    html: '<svg viewBox="0 0 36 46" width="36" height="46"><path d="M18 44S3 29 3 17a15 15 0 0 1 30 0c0 12-15 27-15 27Z" fill="#4b1d5e" stroke="#fff" stroke-width="2.5"/><circle cx="18" cy="17" r="6" fill="#ffc21a"/></svg>',
  });

const LAST = "ui.lastLocation"; // the one the classic interface remembers too
export const lastLocation = () => readPref<Location | null>(LAST, null);
export const rememberLocation = (location: Location) => writePref(LAST, location);
