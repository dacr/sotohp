"use client";

// Leaflet + marker-clustering stays fully imperative (a useEffect-managed map instance), matching
// how it already worked — this is imperative logic (batched marker loading, lazily-resolved
// popups) that doesn't fit a declarative React-Leaflet wrapper any better than it fit vanilla DOM
// updates. Only the library import moved, from CDN globals to npm packages.
import { useRouter, useSearchParams } from "next/navigation";
import { Suspense, useEffect, useRef, useState } from "react";
import type * as Leaflet from "leaflet";
import type { Media, MediaLocation } from "../../lib/api-client";
import { useAuth } from "../../lib/keycloak-auth";
import { fixLeafletDefaultIcon } from "../../lib/leaflet-fix-icons";
import { getCachedMapLocations, getSavedMapView, saveMapView, setCachedMapLocations } from "../../lib/map-cache";
import { displayRotationDegrees, rotatedImageBox } from "../../lib/orientation";

const MARKER_BATCH_SIZE = 200;
const MARKER_BATCH_INTERVAL_MS = 250;
const POPUP_IMAGE_WIDTH = 200;
const FOCUS_ZOOM = 16;
// Each place shows its photo's miniature in a round pin. Only the markers left alone by the cluster
// are in the DOM, so only the miniatures of the places in view are fetched (and cached by the browser).
const PHOTO_PIN_SIZE = 46;
const CLUSTER_RADIUS = 50;

type Focus = { key: string; lat: number | null; lon: number | null };

export default function MapPage() {
  // useSearchParams needs a Suspense boundary for the static export.
  return (
    <Suspense fallback={<section className="page map-page" />}>
      <MapPageContent />
    </Suspense>
  );
}

function MapPageContent() {
  const { api } = useAuth();
  const router = useRouter();
  const searchParams = useSearchParams();
  const focusKey = searchParams.get("media");
  const focusLat = parseCoordinate(searchParams.get("lat"));
  const focusLon = parseCoordinate(searchParams.get("lon"));
  const mapDivRef = useRef<HTMLDivElement>(null);
  const mapRef = useRef<Leaflet.Map | null>(null);
  const clusterRef = useRef<Leaflet.MarkerClusterGroup | null>(null);
  const markersByKeyRef = useRef<Map<string, Leaflet.Marker>>(new Map());
  const addedKeysRef = useRef<Set<string>>(new Set());
  const bagNameCacheRef = useRef<Map<string, Promise<string>>>(new Map());
  const mediaCacheRef = useRef<Map<string, Promise<Media | null>>>(new Map());
  const loadingRef = useRef(false);
  const [status, setStatus] = useState("");
  // Media requested through `?media=` (e.g. from the viewer's Location link): once its marker is in
  // the cluster, zoom down to it and open its popup. Cleared after the first successful focus.
  const focusRef = useRef<Focus | null>(null);

  function tryFocus() {
    const focus = focusRef.current;
    const cluster = clusterRef.current;
    if (!focus || !cluster) return;
    const marker = markersByKeyRef.current.get(focus.key);
    if (!marker || !cluster.hasLayer(marker)) return;
    focusRef.current = null;
    cluster.zoomToShowLayer(marker, () => marker.openPopup());
  }

  async function getBagNameCached(bagId: string | undefined): Promise<string> {
    if (!bagId) return "";
    const cache = bagNameCacheRef.current;
    let p = cache.get(bagId);
    if (!p) {
      p = api
        .getBag(bagId)
        .then((bag) => bag?.name || "")
        .catch(() => "");
      cache.set(bagId, p);
    }
    return p;
  }

  // MediaLocation is a lightweight projection and carries no orientation, so the popup has to fetch
  // the media to know how to hang the photo. Only ever on popupopen, and cached, so it costs one
  // request the first time a given marker is opened.
  function getMediaCached(accessKey: string): Promise<Media | null> {
    const cache = mediaCacheRef.current;
    let p = cache.get(accessKey);
    if (!p) {
      p = api.getMediaByKey(accessKey).catch(() => null);
      cache.set(accessKey, p);
    }
    return p;
  }

  function addMarker(L: typeof Leaflet, m: MediaLocation): Leaflet.Marker | null {
    if (addedKeysRef.current.has(m.accessKey)) return null;
    addedKeysRef.current.add(m.accessKey);
    const date = m.shootDateTime || "";
    // The miniature is baked with the original's EXIF orientation only: a photo turned by hand
    // carries what is left to turn (a square img with object-fit:cover still fills the round pin).
    const turn = m.displayRotation ? ` style="transform:rotate(${m.displayRotation}deg)"` : "";
    const marker = L.marker([m.latitude, m.longitude], {
      icon: L.divIcon({
        className: m.starred ? "photo-pin photo-pin-starred" : "photo-pin",
        html: `<img src="${api.mediaMiniatureUrl(m.accessKey)}" alt="" loading="lazy" decoding="async"${turn}>`,
        iconSize: [PHOTO_PIN_SIZE, PHOTO_PIN_SIZE],
        popupAnchor: [0, -PHOTO_PIN_SIZE / 2],
      }),
      title: date ? new Date(date).toLocaleString() : "",
    });
    const starred = m.starred ? "⭐" : "☆";
    marker.bindPopup(`
      <div style="min-width:200px">
        <div style="font-weight:600"><span id="evname-${m.accessKey}">…</span> ${starred}</div>
        <div style="font-size:12px;color:#555">${date ? new Date(date).toLocaleString() : ""}</div>
        <div id="thumbbox-${m.accessKey}" style="position:relative;overflow:hidden;border-radius:6px;margin-top:6px;background:#000;width:${POPUP_IMAGE_WIDTH}px">
          <img id="thumb-${m.accessKey}" alt="media" style="position:absolute;left:50%;top:50%;display:block;transform:translate(-50%,-50%)"/>
        </div>
        <button id="goto-${m.accessKey}" style="margin-top:6px">Open</button>
      </div>
    `);
    marker.on("popupopen", async () => {
      const goBtn = document.getElementById(`goto-${m.accessKey}`);
      if (goBtn) goBtn.onclick = () => router.push(`/?media=${encodeURIComponent(m.accessKey)}`);
      const evEl = document.getElementById(`evname-${m.accessKey}`);
      if (evEl) evEl.textContent = (await getBagNameCached(m.bagId)) || "(no bag)";
      const imgEl = document.getElementById(`thumb-${m.accessKey}`) as HTMLImageElement | null;
      const boxEl = document.getElementById(`thumbbox-${m.accessKey}`);
      if (!imgEl || !boxEl) return;
      // The normalized rendition is baked to the original's EXIF orientation only, so a photo the
      // user rotated by hand still needs the remaining turn applied here - otherwise the popup
      // shows it lying on its side.
      const media = await getMediaCached(m.accessKey);
      const deg = displayRotationDegrees(media);
      imgEl.onload = () => {
        const { boxHeight, imageWidth, imageHeight } = rotatedImageBox(imgEl.naturalWidth, imgEl.naturalHeight, deg, {
          maxWidth: POPUP_IMAGE_WIDTH,
          maxHeight: Infinity,
          allowUpscale: true,
        });
        boxEl.style.height = `${boxHeight}px`;
        imgEl.style.width = `${imageWidth}px`;
        imgEl.style.height = `${imageHeight}px`;
        imgEl.style.transform = `translate(-50%, -50%) rotate(${deg}deg)`;
      };
      imgEl.src = api.mediaNormalizedUrl(m.accessKey);
    });
    markersByKeyRef.current.set(m.accessKey, marker);
    return marker;
  }

  // `forceRefetch` is for the explicit Refresh button — everything else (including the very first
  // mount of any given visit) prefers the module-level cache (lib/map-cache.ts) so navigating away
  // from and back to this tab doesn't re-stream potentially thousands of rows every time.
  function loadMapData(L: typeof Leaflet, opts: { clear?: boolean; forceRefetch?: boolean } = {}) {
    const cluster = clusterRef.current;
    if (!cluster || loadingRef.current) {
      if (loadingRef.current) setStatus("Already loading…");
      return;
    }
    if (opts.clear) {
      cluster.clearLayers();
      addedKeysRef.current.clear();
    }

    const cached = opts.forceRefetch ? null : getCachedMapLocations();
    if (cached) {
      const markers = cached.map((m) => addMarker(L, m)).filter((m): m is Leaflet.Marker => !!m);
      cluster.addLayers(markers);
      tryFocus();
      setStatus(`Done. Markers: ${addedKeysRef.current.size} (cached)`);
      return;
    }

    setStatus("Loading medias with location…");
    loadingRef.current = true;
    const collected: MediaLocation[] = [];
    let pendingBatch: Leaflet.Marker[] = [];
    let lastFlush = performance.now();
    const flush = () => {
      if (pendingBatch.length === 0) return;
      const batch = pendingBatch;
      pendingBatch = [];
      cluster.addLayers(batch);
      tryFocus();
      lastFlush = performance.now();
      setStatus(`Loaded ${addedKeysRef.current.size} markers…`);
    };

    api
      .mediasLocations((m) => {
        collected.push(m);
        const marker = addMarker(L, m);
        if (!marker) return;
        pendingBatch.push(marker);
        const now = performance.now();
        if (pendingBatch.length >= MARKER_BATCH_SIZE || now - lastFlush >= MARKER_BATCH_INTERVAL_MS) flush();
      })
      .then(() => {
        flush();
        loadingRef.current = false;
        setCachedMapLocations(collected);
        setStatus(`Done. Markers: ${addedKeysRef.current.size}`);
      })
      .catch(() => {
        flush();
        loadingRef.current = false;
        setStatus(`Load interrupted. Markers: ${addedKeysRef.current.size}`);
      });
  }

  // Declared before the map-init effect so a deep link's focus is known when the map is created.
  useEffect(() => {
    if (!focusKey) return;
    focusRef.current = { key: focusKey, lat: focusLat, lon: focusLon };
    const map = mapRef.current;
    if (map && focusLat !== null && focusLon !== null) map.setView([focusLat, focusLon], FOCUS_ZOOM);
    tryFocus();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [focusKey, focusLat, focusLon]);

  useEffect(() => {
    let disposed = false;
    (async () => {
      const L = (await import("leaflet")).default;
      fixLeafletDefaultIcon(L);
      await import("leaflet.markercluster");
      if (disposed || !mapDivRef.current) return;
      const focus = focusRef.current;
      const map = L.map(mapDivRef.current);
      // A deep link wins; otherwise come back to wherever the user left the map last time.
      const saved = getSavedMapView();
      if (focus && focus.lat !== null && focus.lon !== null) map.setView([focus.lat, focus.lon], FOCUS_ZOOM);
      else if (saved) map.setView([saved.lat, saved.lon], saved.zoom);
      else map.setView([20, 0], 2);
      map.on("moveend", () => {
        const c = map.getCenter();
        saveMapView({ lat: c.lat, lon: c.lng, zoom: map.getZoom() });
      });
      L.tileLayer("https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png", { attribution: "&copy; OpenStreetMap" }).addTo(map);
      const cluster = (
        L as unknown as { markerClusterGroup: (o: Leaflet.MarkerClusterGroupOptions) => Leaflet.MarkerClusterGroup }
      ).markerClusterGroup({ showCoverageOnHover: false, maxClusterRadius: CLUSTER_RADIUS });
      map.addLayer(cluster);
      mapRef.current = map;
      clusterRef.current = cluster;
      setTimeout(() => map.invalidateSize(true), 0);
      const onResize = () => map.invalidateSize(true);
      window.addEventListener("resize", onResize);
      loadMapData(L);
      return () => window.removeEventListener("resize", onResize);
    })();
    return () => {
      disposed = true;
      mapRef.current?.remove();
      mapRef.current = null;
      clusterRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  async function handleRefresh() {
    const L = (await import("leaflet")).default;
    loadMapData(L, { forceRefetch: true });
  }

  return (
    <section className="page map-page">
      <div className="list-actions">
        <button onClick={handleRefresh}>↻ Refresh map</button>
      </div>
      <div id="map" ref={mapDivRef} />
      <div className="status">{status}</div>
    </section>
  );
}

function parseCoordinate(value: string | null): number | null {
  if (value === null || value.trim() === "") return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}
