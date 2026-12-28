// What the screens read from the server, one hook per kind of data. The live updates (live.tsx) refresh them.
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useCallback, useEffect, useMemo, useRef } from "react";
import { isRefused, type Asset, type Bag, type DetectedFace, type Media, type MediaUpdateBody, type Person, type Portfolio } from "./api-client";
import { degreesToOrientation, effectiveRotationDegrees } from "./orientation";
import { useApi, useTimelineStore } from "./session";

const collator = new Intl.Collator(undefined, { sensitivity: "base", numeric: true });
export const compareText = (a: string, b: string) => collator.compare(a, b);

export function personName(person: Pick<Person, "firstName" | "lastName">): string {
  return `${person.firstName} ${person.lastName}`.trim();
}

/** Text compared without case nor accents. */
export const plain = (text: string) => text.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase();

/** Whether every word of the filter is somewhere in the texts. */
export function matches(filter: string, ...texts: (string | undefined)[]): boolean {
  const words = plain(filter).split(/\s+/).filter(Boolean);
  if (words.length === 0) return true;
  const all = plain(texts.filter(Boolean).join(" "));
  return words.every((word) => all.includes(word));
}

// -- photos ---------------------------------------------------------------------------------------------------------

export function useMedia(accessKey: string | undefined, known?: Media) {
  const api = useApi();
  return useQuery({
    queryKey: ["media", accessKey],
    queryFn: () => api.getMediaByKey(accessKey!),
    enabled: !!accessKey,
    placeholderData: known?.accessKey === accessKey ? known : undefined,
  });
}

/** The photo of an original (faces, portfolios and bags only know the original), null when it has none. */
export function useOriginalKey(originalId: string | undefined) {
  const api = useApi();
  return useQuery({
    queryKey: ["state", originalId],
    queryFn: async () => (await api.getState(originalId!)).mediaAccessKey ?? null,
    enabled: !!originalId,
    staleTime: 10 * 60_000,
  });
}

export function updateBodyOf(media: Media): MediaUpdateBody {
  return {
    description: media.description,
    starred: media.starred,
    keywords: media.keywords,
    orientation: media.orientation,
    shootDateTime: media.shootDateTime,
    userDefinedLocation: media.userDefinedLocation,
    userDefinedPlace: media.userDefinedPlace,
  };
}

export function useMediaActions() {
  const api = useApi();
  const timeline = useTimelineStore();
  const qc = useQueryClient();

  return useMemo(() => {
    const show = (accessKey: string, change: (media: Media) => Media) => {
      qc.setQueryData<Media>(["media", accessKey], (old) => old && change(old));
      timeline.update(accessKey, change);
      for (const name of ["search", "similar", "photoCluster"])
        qc.setQueriesData<Media[]>({ queryKey: [name] }, (old) => (old?.some((media) => media.accessKey === accessKey) ? old.map((media) => (media.accessKey === accessKey ? change(media) : media)) : old));
    };
    return {
      /** Shown at once, taken back if the server refuses. */
      star: async (media: Media, starred: boolean) => {
        await qc.cancelQueries({ queryKey: ["media", media.accessKey] });
        show(media.accessKey, (old) => ({ ...old, starred }));
        try {
          await api.updateMediaStarred(media.accessKey, starred);
        } catch (error) {
          show(media.accessKey, (old) => ({ ...old, starred: !starred }));
          throw error;
        }
      },
      rotate: async (media: Media, degrees: 90 | -90) => {
        const orientation = degreesToOrientation(effectiveRotationDegrees(media) + degrees);
        await qc.cancelQueries({ queryKey: ["media", media.accessKey] });
        show(media.accessKey, (old) => ({ ...old, orientation }));
        try {
          await api.updateMedia(media.accessKey, { ...updateBodyOf(media), orientation });
        } catch (error) {
          show(media.accessKey, (old) => ({ ...old, orientation: media.orientation }));
          throw error;
        }
        // the server turned the boxes of the faces and cut their images again
        void qc.invalidateQueries({ queryKey: ["mediaFaces", media.accessKey] });
        void qc.invalidateQueries({ queryKey: ["face"] });
      },
      save: async (media: Media, body: MediaUpdateBody) => {
        await api.updateMedia(media.accessKey, body);
        await qc.invalidateQueries({ queryKey: ["media", media.accessKey] });
      },
      describeAgain: async (media: Media) => {
        const updated = await api.recomputeMediaAutoDescription(media.accessKey);
        qc.setQueryData(["media", media.accessKey], updated);
      },
    };
  }, [api, qc, timeline]);
}

export function useMediaFaces(accessKey: string | undefined, enabled = true) {
  const api = useApi();
  const qc = useQueryClient();
  return useQuery({
    queryKey: ["mediaFaces", accessKey],
    enabled: enabled && !!accessKey,
    queryFn: async (): Promise<DetectedFace[]> => {
      const ids = await api.getMediaFaces(accessKey!).then((faces) => faces.facesIds ?? []);
      const faces = await Promise.all(ids.map((faceId) => api.getFace(faceId).catch(() => null)));
      const found = faces.filter((face): face is DetectedFace => face !== null);
      for (const face of found) qc.setQueryData(["face", face.faceId], face);
      return found.sort((a, b) => a.box.x - b.box.x);
    },
  });
}

/** Reads a stream of photos as a list. */
const collect = async <T,>(read: (onItem: (item: T) => void) => Promise<void>): Promise<T[]> => {
  const items: T[] = [];
  await read((item) => items.push(item));
  return items;
};

export function useSearch(query: string) {
  const api = useApi();
  return useQuery({
    queryKey: ["search", query],
    enabled: query.trim() !== "",
    queryFn: ({ signal }) => collect<Media>((onItem) => api.mediaSearch(query.trim(), { count: 1000, signal, onItem })),
    staleTime: 5 * 60_000,
  });
}

export function useSimilar(accessKey: string) {
  const api = useApi();
  return useQuery({
    queryKey: ["similar", accessKey],
    queryFn: ({ signal }) => collect<Media>((onItem) => api.mediaSimilar(accessKey, { count: 60, signal, onItem })),
    staleTime: 5 * 60_000,
  });
}

export function usePhotoClusters(enabled = true) {
  const api = useApi();
  return useQuery({
    queryKey: ["clusters", "photos"],
    enabled,
    queryFn: async ({ signal }) => (await collect<import("./api-client").MediaCluster>((onItem) => api.mediasClusters(onItem, signal))).filter((cluster) => cluster.size > 1),
    staleTime: 5 * 60_000,
  });
}

export function useFaceClusters(enabled = true) {
  const api = useApi();
  return useQuery({
    queryKey: ["clusters", "faces"],
    enabled,
    queryFn: async ({ signal }) => (await collect<import("./api-client").FaceCluster>((onItem) => api.facesClusters(onItem, signal))).filter((cluster) => cluster.size > 1),
    staleTime: 5 * 60_000,
  });
}

// Clusters may hold thousands of near duplicates (bursts, documents) : as many as anyone looks at.
export const CLUSTER_LIMIT = 1000;

/** The first items of a stream, the rest not read. */
async function collectUpTo<T>(limit: number, signal: AbortSignal, read: (signal: AbortSignal, onItem: (item: T) => void) => Promise<void>): Promise<T[]> {
  const items: T[] = [];
  const controller = new AbortController();
  const abort = () => controller.abort();
  signal.addEventListener("abort", abort);
  try {
    await read(controller.signal, (item) => {
      if (items.length < limit) items.push(item);
      if (items.length >= limit) abort();
    });
  } catch (error) {
    if (signal.aborted || items.length < limit) throw error;
  } finally {
    signal.removeEventListener("abort", abort);
  }
  return items;
}

export function usePhotoCluster(clusterId: number) {
  const api = useApi();
  return useQuery({
    queryKey: ["photoCluster", clusterId],
    queryFn: ({ signal }) => collectUpTo<Media>(CLUSTER_LIMIT, signal, (inner, onItem) => api.mediaCluster(clusterId, { signal: inner, onItem })),
    staleTime: 5 * 60_000,
  });
}

export function useFaceCluster(clusterId: number) {
  const api = useApi();
  return useQuery({
    queryKey: ["faceCluster", clusterId],
    queryFn: ({ signal }) => collectUpTo<DetectedFace>(CLUSTER_LIMIT, signal, (inner, onItem) => api.faceCluster(clusterId, { signal: inner, onItem })),
    staleTime: 5 * 60_000,
  });
}

// -- faces and persons ----------------------------------------------------------------------------------------------

export function useInferredFaces(enabled = true) {
  const api = useApi();
  return useQuery({ queryKey: ["inferredFaces"], enabled, queryFn: ({ signal }) => api.listInferredFaces(signal), staleTime: 5 * 60_000, gcTime: 30 * 60_000 });
}

export function usePersonFaces(personId: string) {
  const api = useApi();
  return useQuery({ queryKey: ["personFaces", personId], queryFn: ({ signal }) => api.listPersonFaces(personId, signal), staleTime: 60_000 });
}

export function usePersons() {
  const api = useApi();
  return useQuery({
    queryKey: ["persons"],
    queryFn: async () => (await api.listPersons()).sort((a, b) => compareText(a.lastName, b.lastName) || compareText(a.firstName, b.firstName)),
    staleTime: 60_000,
  });
}

export function usePersonNames(): (personId: string | undefined) => string {
  const { data } = usePersons();
  const names = useMemo(() => new Map(data?.map((person) => [person.id, personName(person)])), [data]);
  return useCallback((personId) => (personId && names.get(personId)) || "Unknown person", [names]);
}

// -- bags, portfolios, owners, stores -------------------------------------------------------------------------------

export function useBags() {
  const api = useApi();
  return useQuery({
    queryKey: ["bags"],
    queryFn: async (): Promise<Bag[]> => (await api.listBags()).sort((a, b) => Date.parse(b.timestamp ?? "0") - Date.parse(a.timestamp ?? "0")),
    staleTime: 60_000,
  });
}

export function usePortfolios() {
  const api = useApi();
  return useQuery({ queryKey: ["portfolios"], queryFn: async (): Promise<Portfolio[]> => (await api.listPortfolios()).sort((a, b) => compareText(a.name, b.name)), staleTime: 60_000 });
}

export function usePortfolio(portfolioId: string) {
  const api = useApi();
  return useQuery({ queryKey: ["portfolio", portfolioId], queryFn: () => api.getPortfolio(portfolioId), staleTime: 30_000 });
}

/** The portfolios holding each original. */
export function usePortfoliosByOriginal(): Map<string, Portfolio[]> {
  const { data } = usePortfolios();
  return useMemo(() => {
    const map = new Map<string, Portfolio[]>();
    for (const portfolio of data ?? [])
      for (const originalId of new Set((portfolio.assets ?? []).map((asset) => asset.originalId))) {
        const list = map.get(originalId);
        if (list) list.push(portfolio);
        else map.set(originalId, [portfolio]);
      }
    return map;
  }, [data]);
}

export function usePortfolioChanges(portfolioId: string) {
  const api = useApi();
  const qc = useQueryClient();
  return useMemo(() => {
    const done = () => Promise.all([qc.invalidateQueries({ queryKey: ["portfolio", portfolioId] }), qc.invalidateQueries({ queryKey: ["portfolios"] })]);
    return {
      add: async (asset: Asset) => (await api.addPortfolioAsset(portfolioId, asset), done()),
      change: async (before: Asset, after: Asset) => (await api.updatePortfolioAsset(portfolioId, before, after), done()),
      remove: async (asset: Asset) => (await api.removePortfolioAsset(portfolioId, asset), done()),
    };
  }, [api, qc, portfolioId]);
}

export function useOwners() {
  const api = useApi();
  return useQuery({ queryKey: ["owners"], queryFn: () => api.listOwners(), staleTime: 5 * 60_000 });
}

export function useStores() {
  const api = useApi();
  return useQuery({ queryKey: ["stores"], queryFn: () => api.listStores(), staleTime: 5 * 60_000 });
}

// -- synchronization and operations ---------------------------------------------------------------------------------

export function useSync() {
  const api = useApi();
  const qc = useQueryClient();
  const query = useQuery({
    queryKey: ["sync"],
    queryFn: () => api.synchronizeStatus(),
    retry: (count, error) => !isRefused(error) && count < 2,
    // the live events tell about it every second ; this only covers a cut connection or a server gone away
    refetchInterval: (state) => (state.state.data?.running || (state.state.error && !isRefused(state.state.error)) ? 15_000 : false),
  });
  const again = () => qc.invalidateQueries({ queryKey: ["sync"] });
  const start = useMutation({ mutationFn: (days: number | undefined) => api.synchronizeStart(days), onSettled: again });
  const stop = useMutation({ mutationFn: () => api.synchronizeStop(), onSettled: again });
  return { status: query.data, refused: isRefused(query.error), unreachable: !!query.error && !isRefused(query.error), start, stop };
}

/** Mounted once : tells the app when a synchronization brought new photos, as soon as they can be shown. */
export function useNewMediasWatch() {
  const { status } = useSync();
  const qc = useQueryClient();
  const before = useRef<{ running: boolean; phase: string } | null>(null);
  const running = !!status?.running;
  const phase = status?.phase ?? "";
  useEffect(() => {
    const last = before.current;
    before.current = { running, phase };
    if (!last?.running) return;
    // published once processed, before their long analysis by the AI models
    if (!running || (phase === "analysing" && last.phase !== "analysing")) {
      window.dispatchEvent(new Event("sotohp:new-medias"));
      for (const name of ["state", "bags", "search"]) void qc.invalidateQueries({ queryKey: [name] });
    }
  }, [running, phase, qc]);
}

export function useOperations() {
  const api = useApi();
  return useQuery({
    queryKey: ["operations"],
    queryFn: () => api.operationList(),
    retry: (count, error) => !isRefused(error) && count < 2,
    refetchInterval: (state) => (state.state.data?.some((operation) => operation.running) ? 5_000 : false),
  });
}
