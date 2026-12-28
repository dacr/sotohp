// Photos, or faces, that look alike, as grouped by the clustering operations.
import { useMemo } from "react";
import { CLUSTER_LIMIT, useFaceCluster, useFaceClusters, usePhotoCluster, usePhotoClusters } from "../lib/data";
import { useFaceUrl } from "../lib/faces";
import { count, plural } from "../lib/format";
import { usePref } from "../lib/prefs";
import { Link, replaceQuery, useRoute } from "../lib/router";
import { DecideAll, FaceWall, WallSizeButtons } from "../ui/FaceWall";
import { useNarrow } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { Empty, LoadError, Segmented, Spinner, Toggle } from "../ui/kit";
import { PhotoList } from "../ui/PhotoList";
import { PhotoImage } from "../ui/PhotoTile";
import { TopBar } from "../ui/Shell";
import { VirtualGrid } from "../ui/VirtualGrid";

const HIDE_CONFIRMED = "app.clusters.hideConfirmed";

export function Clusters() {
  const { query } = useRoute();
  const kind = query.get("kind") === "faces" ? "faces" : "photos";
  const narrow = useNarrow();
  const [hideConfirmed, setHideConfirmed] = usePref(HIDE_CONFIRMED, true);
  const photos = usePhotoClusters(kind === "photos");
  const faces = useFaceClusters(kind === "faces");
  const faceUrl = useFaceUrl();
  const { data, error, refetch } = kind === "photos" ? photos : faces;

  const shown = useMemo(() => {
    if (kind === "photos") return (photos.data ?? []).map((cluster) => ({ id: cluster.clusterId, size: cluster.size, cover: cluster.coverAccessKey, confirmed: 0 }));
    return (faces.data ?? []).filter((cluster) => !hideConfirmed || cluster.confirmedCount < cluster.size).map((cluster) => ({ id: cluster.clusterId, size: cluster.size, cover: cluster.coverFaceId, confirmed: cluster.confirmedCount }));
  }, [kind, photos.data, faces.data, hideConfirmed]);

  return (
    <>
      <TopBar title="Clusters" subtitle={data && plural(shown.length, "cluster")}>
        <div className="top-bar-tools">
          <Segmented
            label="Clusters of"
            value={kind}
            onChange={(next) => replaceQuery({ kind: next === "faces" ? "faces" : undefined })}
            options={[
              { value: "photos", label: "Photos" },
              { value: "faces", label: "Faces" },
            ]}
          />
          {kind === "faces" && <Toggle label="Hide the ones fully named" checked={hideConfirmed} onChange={setHideConfirmed} />}
        </div>
      </TopBar>
      {!data && !error && <Spinner label="Loading the clusters" />}
      {!data && error && <LoadError what="the clusters" error={error} retry={() => void refetch()} />}
      {data && shown.length === 0 && (
        <Empty icon="clusters" title={data.length > 0 ? "Every face is named" : "No cluster yet"}>
          <p>{data.length > 0 ? "The clusters fully named are hidden." : `Start ${kind === "photos" ? "the similar photos" : "the similar faces"} clustering from Settings.`}</p>
          {data.length === 0 && (
            <Link to="/settings" className="button">
              Open settings
            </Link>
          )}
        </Empty>
      )}
      <VirtualGrid key={kind} count={shown.length} minWidth={kind === "photos" ? 160 : 130} minColumns={kind === "photos" ? 2 : 3} gap={narrow ? 6 : 12}>
        {(index, box) => {
          const cluster = shown[index];
          return (
            <Link key={cluster.id} to={`/clusters/${kind}/${cluster.id}`} className="cluster" style={box} aria-label={plural(cluster.size, kind === "photos" ? "photo" : "face")}>
              <span className="tile-frame">
                {cluster.cover && kind === "photos" && <PhotoImage accessKey={cluster.cover} size={box.width} />}
                {cluster.cover && kind === "faces" && <img className="tile-image" src={faceUrl(cluster.cover)} alt="" loading="lazy" draggable={false} />}
                {!cluster.cover && <Icon name="clusters" size={32} />}
              </span>
              <span className="count-badge">{cluster.confirmed > 0 ? `${count(cluster.confirmed)} of ${count(cluster.size)} named` : count(cluster.size)}</span>
            </Link>
          );
        }}
      </VirtualGrid>
    </>
  );
}

const sizeText = (loaded: number, one: string) => (loaded >= CLUSTER_LIMIT ? `The first ${count(CLUSTER_LIMIT)} ${one}s` : plural(loaded, one));

export function PhotoCluster({ clusterId }: { clusterId: number }) {
  const { data: medias, error, refetch } = usePhotoCluster(clusterId);
  const header = (sizeButtons: React.ReactNode) => <TopBar back="/clusters" title="Photos that look alike" subtitle={medias && sizeText(medias.length, "photo")} actions={sizeButtons} />;
  if (medias?.length) return <PhotoList id={`cluster:${clusterId}`} medias={medias} header={header} />;
  return (
    <>
      {header(null)}
      {!medias && !error && <Spinner label="Loading the photos" />}
      {!medias && error && <LoadError what="this cluster" error={error} retry={() => void refetch()} />}
      {medias && <Empty icon="clusters" title="This cluster is gone" children={<p>The clusters are renumbered each time the clustering runs.</p>} />}
    </>
  );
}

export function FaceClusterFaces({ clusterId }: { clusterId: number }) {
  const { data: faces, error, refetch } = useFaceCluster(clusterId);
  const [hideConfirmed, setHideConfirmed] = usePref(HIDE_CONFIRMED, true);
  const confirmed = faces?.filter((face) => face.identifiedPersonId).length ?? 0;
  const shown = useMemo(() => (faces ?? []).filter((face) => !hideConfirmed || !face.identifiedPersonId), [faces, hideConfirmed]);
  const suggested = shown.filter((face) => !face.identifiedPersonId && face.inferredIdentifiedPersonId && !face.inferredIgnore);
  return (
    <>
      <TopBar back="/clusters?kind=faces" title="Faces that look alike" subtitle={faces && `${sizeText(faces.length, "face")}, ${count(confirmed)} named`} actions={<WallSizeButtons />}>
        <div className="top-bar-tools">
          <Toggle label="Hide the named ones" checked={hideConfirmed} onChange={setHideConfirmed} />
          <DecideAll faces={suggested} />
        </div>
      </TopBar>
      {!faces && !error && <Spinner label="Loading the faces" />}
      {!faces && error && <LoadError what="this cluster" error={error} retry={() => void refetch()} />}
      {faces && shown.length === 0 && <Empty icon="face" title={faces.length ? "Every face is named" : "This cluster is gone"} children={<p>{faces.length ? "Show the named ones to look at them." : "The clusters are renumbered each time the clustering runs."}</p>} />}
      {shown.length > 0 && <FaceWall id={`faces:${clusterId}`} faces={shown} deciding names />}
    </>
  );
}
