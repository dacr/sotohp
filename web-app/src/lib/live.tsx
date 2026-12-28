// The live updates : one connection to the server's events, each of them refreshes what it may have changed.
import { useQueryClient, type QueryKey } from "@tanstack/react-query";
import { useEffect } from "react";
import { createFaceEventSync } from "./faces";
import { forgetLocations } from "./locations";
import { useSession } from "./session";
import { connectEvents, type ApiEvent } from "./sse";

function queriesOf({ entity, id }: ApiEvent): QueryKey[] {
  switch (entity) {
    case "owner":
      return [["owners"]];
    case "store":
      return [["stores"]];
    case "person":
      return [["persons"]];
    case "portfolio":
      return [["portfolios"], ["portfolio", ...(id ? [id] : [])]];
    case "erahs":
      return id ? [["erahs", id]] : [["erahs"]];
    case "bag":
      return [["bags"]];
    case "media":
      return id ? [["media", id], ["mediaFaces", id]] : [];
    case "face":
      return id ? [["mediaFaces"]] : [["inferredFaces"], ["personFaces"], ["faceCluster"], ["mediaFaces"]];
    case "sync":
      return [["sync"]];
    case "operation":
      return [["operations"]];
    default:
      return [];
  }
}

export function LiveUpdates() {
  const { api, getToken, timeline } = useSession();
  const queryClient = useQueryClient();

  useEffect(() => {
    const syncFace = createFaceEventSync(queryClient, api);
    let reload: ReturnType<typeof setTimeout> | null = null;
    const reloadTimeline = (delay: number) => {
      if (reload) clearTimeout(reload);
      reload = setTimeout(() => void timeline.load(true), delay);
    };
    const stop = connectEvents(getToken, (event) => {
      if (event.entity === "face" && event.id) syncFace(event.id, event.action);
      for (const queryKey of queriesOf(event)) void queryClient.invalidateQueries({ queryKey });
      if (event.entity === "media" || event.entity === "bag") forgetLocations();
      if (event.entity === "media" && event.id) {
        const accessKey = event.id;
        if (event.action !== "updated") reloadTimeline(2000);
        else if (timeline.isLoaded(accessKey))
          api
            .getMediaByKey(accessKey)
            // a new date moved it elsewhere in the timeline, under another key
            .then((media) => (media.accessKey === accessKey ? timeline.update(accessKey, () => media) : reloadTimeline(500)))
            .catch(() => reloadTimeline(500));
      }
    }, () => {
      forgetLocations();
      reloadTimeline(0);
      void queryClient.invalidateQueries();
    });
    // the end of a synchronization, or of its first part : the new photos can be shown (see useSync)
    const onNewMedias = () => {
      forgetLocations();
      reloadTimeline(200);
    };
    window.addEventListener("sotohp:new-medias", onNewMedias);
    return () => {
      stop();
      if (reload) clearTimeout(reload);
      window.removeEventListener("sotohp:new-medias", onNewMedias);
    };
  }, [api, getToken, timeline, queryClient]);

  return null;
}
