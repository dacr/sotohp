// What is known about a photo. Each fact leads to where it makes sense : its date to the timeline, its place to the map,
// a keyword to the search, a face to its person.
import { useState, type ReactNode } from "react";
import type { DetectedFace, Media } from "../lib/api-client";
import { personName, useMediaActions, useOwners, usePersonNames, usePortfoliosByOriginal, useStores } from "../lib/data";
import { useFaceActions, useFaceUrl } from "../lib/faces";
import { cameraFacts, dateTime, placeName } from "../lib/format";
import { mediaTimestamp } from "../lib/media-timestamp";
import { Link } from "../lib/router";
import { Icon, type IconName } from "../ui/icons";
import { attempt, copyText, IconButton, toast } from "../ui/kit";
import { useWritesAllowed } from "../ui/Unlock";

interface InfoPanelProps {
  media: Media;
  faces: DetectedFace[] | undefined;
  onEdit: () => void;
  onEditFace: (face: DetectedFace) => void;
  onFacesChanged: () => void;
  onAddToPortfolio: () => void;
  onAddFace: () => void;
}

function Fact({ icon, children, className }: { icon: IconName; children: ReactNode; className?: string }) {
  return (
    <div className={`fact ${className ?? ""}`}>
      <Icon name={icon} size={22} />
      <div>{children}</div>
    </div>
  );
}

export function InfoPanel({ media, faces, onEdit, onEditFace, onFacesChanged, onAddToPortfolio, onAddFace }: InfoPanelProps) {
  const { describeAgain } = useMediaActions();
  const { identify } = useFaceActions();
  const faceUrl = useFaceUrl();
  const nameOf = usePersonNames();
  const writesAllowed = useWritesAllowed();
  const portfolios = usePortfoliosByOriginal().get(media.original.id) ?? [];
  const { data: stores } = useStores();
  const { data: owners } = useOwners();
  const [describing, setDescribing] = useState(false);

  const store = stores?.find((candidate) => candidate.id === media.original.storeId);
  const owner = owners?.find((candidate) => candidate.id === store?.ownerId);
  const camera = cameraFacts(media);
  const place = placeName(media.place, "full");
  // green : where the camera or the user says it was taken, orange : deduced from the photos taken around the same time
  const locationOrigin = !media.location ? "none" : media.userDefinedLocation || media.original.location ? "exact" : "estimated";
  const suggestions = (faces ?? []).filter((face) => !face.identifiedPersonId && face.inferredIdentifiedPersonId && !face.inferredIgnore);

  return (
    <div className="info">
      <Fact icon="calendar">
        <Link to={`/?photo=${media.accessKey}`} title="Show in Photos">
          {dateTime(mediaTimestamp(media), true)}
        </Link>
        {media.bag && (
          <p>
            <Link to={`/bags?q=${encodeURIComponent(media.bag.name)}`}>{media.bag.name}</Link>
          </p>
        )}
      </Fact>

      <Fact icon="edit">
        <button type="button" className={`plain ${media.description ? "" : "muted"}`} onClick={onEdit}>
          {media.description || "Add a description"}
        </button>
      </Fact>

      {(media.autoDescription || writesAllowed) && (
        <Fact icon="sparkle">
          <p className={media.autoDescription ? "" : "muted"}>{describing ? "Looking at the photo…" : media.autoDescription || "No automatic description yet"}</p>
          {writesAllowed && (
            <button
              type="button"
              className="text-button"
              disabled={describing}
              onClick={async () => {
                setDescribing(true);
                await attempt(() => describeAgain(media), "The photo could not be described", "Description renewed");
                setDescribing(false);
              }}
            >
              {media.autoDescription ? "Describe again" : "Describe"}
            </button>
          )}
        </Fact>
      )}

      {faces && (faces.length > 0 || writesAllowed) && (
        <section>
          <header>
            <h3>{faces.length > 0 ? "Persons" : "No face found"}</h3>
            {suggestions.length > 0 && (
              <button
                type="button"
                className="text-button"
                onClick={async () => {
                  const failed = await identify(suggestions.map((face) => ({ faceId: face.faceId, personId: face.inferredIdentifiedPersonId! })));
                  toast(failed ? "Some faces were not confirmed" : "Faces confirmed", { bad: failed > 0 });
                  onFacesChanged();
                }}
              >
                Confirm {suggestions.length === 1 ? "the suggestion" : `all ${suggestions.length}`}
              </button>
            )}
            <button type="button" className="text-button" onClick={onAddFace}>
              Add a face
            </button>
          </header>
          <ul className="info-faces">
            {faces.map((face) => (
              <li key={face.faceId}>
                <button type="button" className={face.identifiedPersonId ? "" : face.inferredIdentifiedPersonId && !face.inferredIgnore ? "suggested" : "unknown"} onClick={() => onEditFace(face)}>
                  <img src={faceUrl(face)} alt="" draggable={false} />
                  <span>{face.identifiedPersonId ? nameOf(face.identifiedPersonId) : face.inferredIdentifiedPersonId && !face.inferredIgnore ? `${nameOf(face.inferredIdentifiedPersonId)}?` : "Who?"}</span>
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}

      <Fact icon="map" className={`location-${locationOrigin}`}>
        {media.location ? (
          <>
            <Link to={`/map?media=${media.accessKey}&lat=${media.location.latitude}&lon=${media.location.longitude}`}>{place || `${media.location.latitude.toFixed(5)}, ${media.location.longitude.toFixed(5)}`}</Link>
            <p>{media.userDefinedLocation ? "Chosen by hand" : media.original.location ? "From the photo's GPS" : "Estimated from the photos taken around it"}</p>
          </>
        ) : (
          <button type="button" className="plain muted" onClick={onEdit}>
            Add a location
          </button>
        )}
      </Fact>

      {(camera.name || camera.facts.length > 0) && (
        <Fact icon="camera">
          <span>{camera.name ?? "Unknown camera"}</span>
          {camera.facts.length > 0 && (
            <ul className="camera-facts">
              {camera.facts.map((fact) => (
                <li key={fact}>{fact}</li>
              ))}
            </ul>
          )}
        </Fact>
      )}

      {(media.keywords?.length ?? 0) > 0 && (
        <Fact icon="tag">
          <div className="chips">
            {media.keywords!.map((keyword) => (
              <Link key={keyword} className="chip" to={`/search?q=${encodeURIComponent(keyword)}`}>
                {keyword}
              </Link>
            ))}
          </div>
        </Fact>
      )}

      <Fact icon="portfolios">
        {portfolios.map((portfolio) => (
          <p key={portfolio.id} className="linked">
            <Link to={`/portfolios/${portfolio.id}`}>{portfolio.name}</Link>
          </p>
        ))}
        <button type="button" className="text-button" onClick={onAddToPortfolio}>
          Add to a portfolio
        </button>
      </Fact>

      {(owner || media.original.artistInfo) && (
        <Fact icon="user">
          <span>{owner ? personName(owner) : media.original.artistInfo}</span>
          {owner && media.original.artistInfo && <p>{media.original.artistInfo}</p>}
        </Fact>
      )}

      <Fact icon="id" className="photo-id">
        <code>{media.original.id}</code>
        <IconButton icon="copy" size={18} label="Copy the id" onClick={() => copyText(media.original.id, "Photo id")} />
      </Fact>
    </div>
  );
}
