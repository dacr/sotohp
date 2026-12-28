// The faces shown by several screens at once (a person's faces, the ones to confirm, a cluster) and what changes them.
// A change is applied to every loaded list right away, whole selections in one go ; the requests follow, a few at a
// time, and the faces whose request failed are read again. What other devices do comes by the live events, face by face.
import { useQuery, useQueryClient, type QueryClient } from "@tanstack/react-query";
import { useMemo } from "react";
import { faceBoxVersion, type ApiClient, type DetectedFace, type FaceCreate } from "./api-client";
import { useApi } from "./session";
import { WritesLockedError } from "./write-lock";

type FaceChange = (face: DetectedFace) => DetectedFace | null;

/** Which faces a cached list holds, by its query key ; null for the queries that are not lists of faces. */
function belongs(key: readonly unknown[], face: DetectedFace): boolean | null {
  switch (key[0]) {
    case "inferredFaces":
      return !face.identifiedPersonId && !!face.inferredIdentifiedPersonId;
    case "personFaces":
      return (face.identifiedPersonId || face.inferredIdentifiedPersonId) === key[1];
    case "faceCluster":
      return true;
    default:
      return null;
  }
}

function changeFaces(qc: QueryClient, changes: Map<string, FaceChange>) {
  if (changes.size === 0) return;
  const changed = new Map<string, DetectedFace>();
  for (const faceId of changes.keys()) {
    const known = qc.getQueryData<DetectedFace>(["face", faceId]);
    if (!known) continue;
    const next = changes.get(faceId)!(known);
    if (next) {
      qc.setQueryData(["face", faceId], next);
      changed.set(faceId, next);
    } else qc.removeQueries({ queryKey: ["face", faceId] });
  }
  const lists = qc.getQueryCache().findAll({ predicate: (query) => ["inferredFaces", "personFaces", "faceCluster"].includes(query.queryKey[0] as string) });
  for (const query of lists) {
    const faces = query.state.data as DetectedFace[] | undefined;
    if (!faces) continue;
    // an answer still on its way was made before the change, it would undo it
    if (query.state.fetchStatus === "fetching") void qc.cancelQueries({ queryKey: query.queryKey, exact: true });
    const present = new Set<string>();
    let touched = false;
    const next: DetectedFace[] = [];
    for (const face of faces) {
      const change = changes.get(face.faceId);
      if (!change) {
        next.push(face);
        continue;
      }
      touched = true;
      const after = change(face);
      if (after) changed.set(after.faceId, after);
      if (after && belongs(query.queryKey, after)) {
        next.push(after);
        present.add(after.faceId);
      }
    }
    // the faces that now belong here, the screens sort them (the members of a cluster only change with the clustering)
    if (query.queryKey[0] !== "faceCluster")
      for (const face of changed.values()) {
        if (present.has(face.faceId) || !belongs(query.queryKey, face)) continue;
        next.push(face);
        touched = true;
      }
    if (touched) qc.setQueryData(query.queryKey, next);
  }
}

/** Runs a task over the items, a few at a time, and gives back the ones that failed. A refused unlock stops it all. */
export async function runPooled<T>(items: T[], task: (item: T) => Promise<unknown>, limit = 8): Promise<T[]> {
  const failed: T[] = [];
  let next = 0;
  let refused: WritesLockedError | null = null;
  const worker = async () => {
    while (next < items.length) {
      const item = items[next++];
      if (refused) {
        failed.push(item);
        continue;
      }
      try {
        await task(item);
      } catch (error) {
        if (error instanceof WritesLockedError) refused = error;
        failed.push(item);
      }
    }
  };
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return failed;
}

// The server also announces the changes made here : the first announcement of each is of no use.
const ownChanges = new Map<string, number>();
const OWN_CHANGE_TTL = 30_000;
const markOwn = (faceIds: string[]) => faceIds.forEach((faceId) => ownChanges.set(faceId, Date.now() + OWN_CHANGE_TTL));
const unmarkOwn = (faceIds: string[]) => faceIds.forEach((faceId) => ownChanges.delete(faceId));
function isOwnEcho(faceId: string): boolean {
  const expiry = ownChanges.get(faceId);
  ownChanges.delete(faceId);
  return expiry !== undefined && expiry >= Date.now();
}

// A face image keeps its address when it is cut again (after a rotation) : its box, and a count of the announced
// changes, are added to the address so that the browser asks for the new one.
const REVISIONS = ["faceRevisions"];

function bumpRevisions(qc: QueryClient, faceIds: string[]) {
  qc.setQueryData<Record<string, number>>(REVISIONS, (old) => {
    const next = { ...old };
    for (const faceId of faceIds) next[faceId] = (next[faceId] ?? 0) + 1;
    return next;
  });
}

/** The address of a face image, from the face or from its id alone. */
export function useFaceUrl(): (face: string | Pick<DetectedFace, "faceId" | "box">) => string {
  const api = useApi();
  const { data } = useQuery<Record<string, number>>({ queryKey: REVISIONS, queryFn: () => ({}), initialData: {}, staleTime: Infinity, gcTime: Infinity });
  return (face) => {
    const faceId = typeof face === "string" ? face : face.faceId;
    const revision = data[faceId] ? `~${data[faceId]}` : "";
    return api.faceImageUrl(faceId, (typeof face === "string" ? "" : faceBoxVersion(face)) + revision || undefined);
  };
}

export async function readFacesAgain(qc: QueryClient, api: ApiClient, faceIds: string[], deleted: string[] = []) {
  const fresh = new Map<string, DetectedFace>();
  const unreadable = await runPooled(faceIds, async (faceId) => fresh.set(faceId, await api.getFace(faceId)));
  const changes = new Map<string, FaceChange>();
  for (const faceId of [...unreadable, ...deleted]) changes.set(faceId, () => null);
  for (const [faceId, face] of fresh) {
    qc.setQueryData(["face", faceId], face);
    changes.set(faceId, () => face);
  }
  bumpRevisions(qc, [...fresh.keys()]);
  changeFaces(qc, changes);
}

/** For the live events : they come one face at a time, hundreds in a burst after a bulk action. */
export function createFaceEventSync(qc: QueryClient, api: ApiClient): (faceId: string, action: string) => void {
  const pending = new Map<string, string>();
  let timer: ReturnType<typeof setTimeout> | null = null;
  return (faceId, action) => {
    if (action === "updated" && isOwnEcho(faceId)) return;
    pending.set(faceId, action);
    timer ??= setTimeout(() => {
      timer = null;
      const entries = [...pending];
      pending.clear();
      const ids = (deleted: boolean) => entries.filter(([, act]) => (act === "deleted") === deleted).map(([id]) => id);
      void readFacesAgain(qc, api, ids(false), ids(true));
    }, 250);
  };
}

const identified =
  (personId: string): FaceChange =>
  (face) => ({
    faceId: face.faceId,
    originalId: face.originalId,
    box: face.box,
    timestamp: face.timestamp,
    identifiedPersonId: personId, // the server drops what was inferred once a person is given by hand
  });

export interface FaceActions {
  /** Each resolves to the number of faces whose request failed. */
  identify: (faces: { faceId: string; personId: string }[]) => Promise<number>;
  unidentify: (faceId: string) => Promise<number>;
  ignore: (faceIds: string[]) => Promise<number>;
  restore: (faceIds: string[]) => Promise<number>;
  remove: (faceId: string) => Promise<number>;
  create: (face: FaceCreate) => Promise<DetectedFace>;
}

export function useFaceActions(): FaceActions {
  const api = useApi();
  const qc = useQueryClient();
  return useMemo(() => {
    async function apply(changes: Map<string, FaceChange>, call: (faceId: string) => Promise<unknown>): Promise<number> {
      const faceIds = [...changes.keys()];
      markOwn(faceIds);
      changeFaces(qc, changes);
      const failed = await runPooled(faceIds, call);
      if (failed.length > 0) {
        unmarkOwn(failed);
        await readFacesAgain(qc, api, failed);
        // the lists these faces were taken out of
        for (const name of ["inferredFaces", "personFaces"]) void qc.invalidateQueries({ queryKey: [name] });
      }
      return failed.length;
    }
    return {
      identify: (faces) => {
        const persons = new Map(faces.map((face) => [face.faceId, face.personId]));
        return apply(new Map(faces.map((face) => [face.faceId, identified(face.personId)])), (faceId) => api.setFacePerson(faceId, persons.get(faceId)!));
      },
      unidentify: (faceId) => apply(new Map([[faceId, (face) => ({ ...face, identifiedPersonId: undefined })]]), () => api.removeFacePerson(faceId)),
      ignore: (faceIds) => apply(new Map(faceIds.map((id) => [id, (face) => ({ ...face, inferredIgnore: true })])), (id) => api.ignoreFace(id)),
      restore: (faceIds) => apply(new Map(faceIds.map((id) => [id, (face) => ({ ...face, inferredIgnore: undefined })])), (id) => api.restoreFace(id)),
      remove: (faceId) => apply(new Map([[faceId, () => null]]), () => api.deleteFace(faceId)),
      create: async (body) => {
        const face = await api.createFace(body);
        qc.setQueryData(["face", face.faceId], face);
        return face;
      },
    };
  }, [api, qc]);
}
