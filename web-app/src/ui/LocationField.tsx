// A place chosen on a map : a tap puts the pin there, the pin can be dragged. The one shown at first may only be known
// from elsewhere (the photo's GPS, its bag) : nothing is chosen until the user moves it.
import type L from "leaflet";
import { useEffect, useRef } from "react";
import type { Location } from "../lib/api-client";
import { createMap, lastLocation, pinIcon, rememberLocation } from "./map";

interface LocationFieldProps {
  value: Location | null;
  onChange: (location: Location | null) => void;
  /** the GPS position of the photo itself */
  photoLocation?: Location;
  /** where the map opens when nothing better is known */
  fallback?: Location;
  leaflet: typeof L;
}

export function LocationField({ value, onChange, photoLocation, fallback, leaflet }: LocationFieldProps) {
  const element = useRef<HTMLDivElement>(null);
  const map = useRef<L.Map | null>(null);
  const pin = useRef<L.Marker | null>(null);
  const change = useRef(onChange);
  change.current = onChange;
  const shown = value ?? photoLocation ?? fallback ?? null;
  const last = lastLocation();

  useEffect(() => {
    const created = createMap(element.current!);
    if (shown) created.setView([shown.latitude, shown.longitude], 14);
    else created.setView([46.5, 2.5], 4);
    created.on("click", (event) => choose(event.latlng));
    map.current = created;
    const observer = new ResizeObserver(() => created.invalidateSize());
    observer.observe(element.current!);
    return () => {
      observer.disconnect();
      created.remove();
      map.current = pin.current = null;
    };
    // the map is made once, the position follows below
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const choose = (at: { lat: number; lng: number }) => {
    const location = { latitude: Number(at.lat.toFixed(7)), longitude: Number((((((at.lng + 180) % 360) + 360) % 360) - 180).toFixed(7)) };
    rememberLocation(location);
    change.current(location);
  };

  const latitude = shown?.latitude;
  const longitude = shown?.longitude;
  useEffect(() => {
    if (!map.current) return;
    if (latitude === undefined || longitude === undefined) {
      pin.current?.remove();
      pin.current = null;
      return;
    }
    if (!pin.current) {
      pin.current = leaflet.marker([latitude, longitude], { draggable: true, icon: pinIcon(), keyboard: false }).addTo(map.current);
      pin.current.on("dragend", () => choose(pin.current!.getLatLng()));
    } else pin.current.setLatLng([latitude, longitude]);
    if (!map.current.getBounds().contains([latitude, longitude])) map.current.setView([latitude, longitude]);
  }, [latitude, longitude, leaflet]);

  return (
    <div className="field location-field">
      <span>Location</span>
      <div ref={element} className={`location-map ${value ? "" : "unset"}`} />
      <small>{value ? `${value.latitude.toFixed(5)}, ${value.longitude.toFixed(5)}, chosen by you` : shown ? "Known without you. Tap the map to choose another place." : "Tap the map to choose the place."}</small>
      <div className="button-row">
        {photoLocation && (
          <button type="button" className="button small" onClick={() => choose({ lat: photoLocation.latitude, lng: photoLocation.longitude })}>
            Use the photo's GPS
          </button>
        )}
        {last && (
          <button type="button" className="button small" onClick={() => choose({ lat: last.latitude, lng: last.longitude })}>
            Use the last place chosen
          </button>
        )}
        {value && (
          <button type="button" className="button small" onClick={() => onChange(null)}>
            Reset
          </button>
        )}
      </div>
    </div>
  );
}
