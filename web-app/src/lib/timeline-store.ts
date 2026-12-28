// The photos of the timeline, read page by page as they are looked at. One store for the whole app : the photo viewer
// walks through the same pages as the grid behind it.
import { useSyncExternalStore } from "react";
import { comparePositions, decodeAccessKey } from "./access-key";
import type { ApiClient, Media, MediaTimeline, MediaTimelineDay } from "./api-client";

const PAGE_SIZE = 100;
// some 4000 photos, enough to scroll back and forth without reading again
const MAX_PAGES = 40;
const MAX_FETCHES = 4;

interface Fetch {
  controller: AbortController;
  promise: Promise<Media[]>;
  /** someone waits for this very page (the viewer, a jump) : scrolling elsewhere does not give it up */
  awaited: boolean;
}

export class TimelineStore {
  private timeline: MediaTimeline | null = null;
  private pages = new Map<number, Media[]>(); // the least recently used first
  private fetches = new Map<number, Fetch>();
  private wanted: number[] = [];
  private listeners = new Set<() => void>();
  private loading: Promise<void> | null = null;
  private version = 0;
  error: unknown = null;

  constructor(private api: ApiClient) {}

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };
  getVersion = () => this.version;

  private changed() {
    this.version++;
    this.listeners.forEach((listener) => listener());
  }

  get ready(): boolean {
    return this.timeline !== null;
  }
  get total(): number {
    return this.timeline?.total ?? 0;
  }
  get days(): MediaTimelineDay[] {
    return this.timeline?.days ?? [];
  }

  /** Reads the timeline, again when it is already known : photos came, left or changed date. */
  load(force = false): Promise<void> {
    if (this.loading) return force ? this.loading.then(() => this.load(true)) : this.loading;
    if (this.timeline && !force) return Promise.resolve();
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
    this.loading = this.api
      .mediasTimeline(PAGE_SIZE, zone)
      .then((timeline) => {
        const before = this.timeline;
        // the pages start at the anchors : the ones whose start did not move are still right, unless a photo was
        // added or removed within them, which moves the start of the next one
        const same = (page: number) =>
          before?.anchors?.[page]?.accessKey === timeline.anchors?.[page]?.accessKey && before?.anchors?.[page + 1]?.accessKey === timeline.anchors?.[page + 1]?.accessKey;
        const lastPage = Math.floor(Math.max(0, timeline.total - 1) / PAGE_SIZE);
        for (const page of [...this.pages.keys()]) if (!same(page) || (page === lastPage && before?.total !== timeline.total)) this.pages.delete(page);
        this.abortFetches();
        this.timeline = timeline;
        this.error = null;
      })
      .catch((error) => {
        this.error = error;
      })
      .finally(() => {
        this.loading = null;
        this.changed();
      });
    return this.loading;
  }

  private abortFetches() {
    for (const fetch of this.fetches.values()) fetch.controller.abort();
    this.fetches.clear();
  }

  /** The photo at that offset if it is there already, nothing is asked to the server. */
  peek(offset: number): Media | undefined {
    return this.pages.get(Math.floor(offset / PAGE_SIZE))?.[offset % PAGE_SIZE];
  }

  /** What is looked at now : its pages are read first, the reading of the pages left behind is given up. */
  want(first: number, last: number) {
    if (!this.timeline || last < first) return;
    const from = Math.floor(Math.max(0, first) / PAGE_SIZE);
    const to = Math.floor(Math.min(this.total - 1, last) / PAGE_SIZE);
    const wanted: number[] = [];
    for (let page = from; page <= to; page++) wanted.push(page);
    this.wanted = wanted;
    for (const [page, fetch] of this.fetches) {
      if (!fetch.awaited && (page < from - 1 || page > to + 1)) {
        fetch.controller.abort();
        this.fetches.delete(page);
      }
    }
    for (const page of wanted) this.touch(page);
    this.pump();
  }

  private pump() {
    for (const page of this.wanted) {
      if (this.fetches.size >= MAX_FETCHES) return;
      if (!this.pages.has(page) && !this.fetches.has(page)) this.fetchPage(page, false).catch(() => {});
    }
  }

  private touch(page: number) {
    const medias = this.pages.get(page);
    if (!medias) return;
    this.pages.delete(page);
    this.pages.set(page, medias);
  }

  /** A page someone waits for ; read again when the timeline was reloaded in the meantime. */
  private async page(page: number): Promise<Media[]> {
    try {
      return await this.fetchPage(page, true);
    } catch (error) {
      if (!(error instanceof DOMException && error.name === "AbortError")) throw error;
      await this.load();
      return this.fetchPage(page, true);
    }
  }

  private fetchPage(page: number, awaited: boolean): Promise<Media[]> {
    const known = this.pages.get(page);
    if (known) return Promise.resolve(known);
    const running = this.fetches.get(page);
    if (running) {
      running.awaited ||= awaited;
      return running.promise;
    }
    const anchor = this.timeline?.anchors?.[page];
    if (!anchor) return Promise.resolve([]);
    const controller = new AbortController();
    const medias: Media[] = [];
    const promise = this.api
      .mediasStreamFromKey(anchor.accessKey, { backward: true, inclusive: true, limit: PAGE_SIZE, signal: controller.signal, onItem: (media) => medias.push(media) })
      .then(() => {
        if (controller.signal.aborted) throw new DOMException("Aborted", "AbortError");
        this.pages.set(page, medias);
        for (const old of this.pages.keys()) {
          if (this.pages.size <= MAX_PAGES) break;
          if (!this.wanted.includes(old)) this.pages.delete(old);
        }
        return medias;
      })
      .finally(() => {
        if (this.fetches.get(page)?.controller === controller) this.fetches.delete(page);
        if (!controller.signal.aborted) {
          this.changed();
          this.pump();
        }
      });
    this.fetches.set(page, { controller, promise, awaited });
    return promise;
  }

  /** The photo at that offset, read from the server when needed. */
  async at(offset: number): Promise<Media | undefined> {
    await this.load();
    if (offset < 0 || offset >= this.total) return undefined;
    return (await this.page(Math.floor(offset / PAGE_SIZE)))[offset % PAGE_SIZE];
  }

  /** The offset of a photo, null when it is not in the timeline. */
  async locate(accessKey: string): Promise<number | null> {
    await this.load();
    const target = decodeAccessKey(accessKey);
    const anchors = this.timeline?.anchors ?? [];
    if (!target || anchors.length === 0) return null;
    // the last page starting at or after the photo, newest first
    let low = 0;
    let high = anchors.length - 1;
    while (low < high) {
      const middle = (low + high + 1) >> 1;
      const position = decodeAccessKey(anchors[middle].accessKey);
      if (position && comparePositions(position, target) >= 0) low = middle;
      else high = middle - 1;
    }
    for (const page of [low, low - 1, low + 1]) {
      if (page < 0 || page >= anchors.length) continue;
      const index = (await this.page(page)).findIndex((media) => media.accessKey === accessKey);
      if (index >= 0) return page * PAGE_SIZE + index;
    }
    return null;
  }

  /** The offset of the newest photo at that time or before it. */
  async locateTime(iso: string): Promise<number> {
    await this.load();
    const seconds = Date.parse(iso) / 1000;
    const anchors = this.timeline?.anchors ?? [];
    if (!Number.isFinite(seconds) || anchors.length === 0) return 0;
    let page = 0;
    while (page + 1 < anchors.length && Date.parse(anchors[page + 1].timestamp) / 1000 > seconds) page++;
    const medias = await this.page(page);
    const index = medias.findIndex((media) => (decodeAccessKey(media.accessKey)?.seconds ?? 0) <= seconds);
    return Math.min(this.total - 1, page * PAGE_SIZE + (index < 0 ? medias.length : index));
  }

  /** The offset of the newest photo of a bag, looked for around the date of the bag. */
  async locateBag(bagId: string, iso: string): Promise<number> {
    const around = await this.locateTime(iso);
    let found = -1;
    // towards the newest ones, a few photos of something else may be in between
    for (let offset = Math.min(this.total - 1, around + 20), others = 0; offset >= 0 && others < 60; offset--) {
      if ((await this.at(offset))?.bag?.id === bagId) {
        found = offset;
        others = 0;
      } else others++;
    }
    return found < 0 ? around : found;
  }

  /** A photo changed (star, rotation, description...) : its new state shown wherever it is loaded. */
  update(accessKey: string, change: (media: Media) => Media) {
    for (const [page, medias] of this.pages) {
      const index = medias.findIndex((media) => media.accessKey === accessKey);
      if (index < 0) continue;
      const next = medias.slice();
      next[index] = change(medias[index]);
      // set on an existing key keeps its place in the map
      this.pages.set(page, next);
      this.changed();
      return;
    }
  }

  isLoaded(accessKey: string): boolean {
    for (const medias of this.pages.values()) if (medias.some((media) => media.accessKey === accessKey)) return true;
    return false;
  }
}

/** Renders again at each change of the timeline. */
export function useTimeline(store: TimelineStore): TimelineStore {
  useSyncExternalStore(store.subscribe, store.getVersion);
  return store;
}
