// Who is this face : a tap on a name is enough. The persons identified lately come first.
import { useQueryClient } from "@tanstack/react-query";
import { useMemo, useState } from "react";
import type { DetectedFace, Person } from "../lib/api-client";
import { matches, personName, usePersonNames, usePersons } from "../lib/data";
import { useFaceActions, useFaceUrl } from "../lib/faces";
import { calendarDay } from "../lib/format";
import { getRecentPersonIds, pushRecentPersonId } from "../lib/recent-persons";
import { useApi } from "../lib/session";
import { PersonEditor } from "../screens/PersonEditor";
import { attempt, confirmChoice, FilterField, Sheet, toast } from "../ui/kit";
import { Icon } from "../ui/icons";

export function PersonFace({ person, size = 44 }: { person: Pick<Person, "chosenFaceId" | "firstName" | "lastName">; size?: number }) {
  const faceUrl = useFaceUrl();
  return (
    <span className="avatar" style={{ width: size, height: size, fontSize: size * 0.36 }}>
      {person.chosenFaceId ? <img src={faceUrl(person.chosenFaceId)} alt="" loading="lazy" draggable={false} /> : `${person.firstName.charAt(0)}${person.lastName.charAt(0)}`}
    </span>
  );
}

/** One face, or several of them given the same name at once. */
export function FaceEditor({ face, also = [], onClose, onChanged }: { face: DetectedFace; also?: DetectedFace[]; onClose: () => void; onChanged?: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const faceUrl = useFaceUrl();
  const actions = useFaceActions();
  const { data: persons } = usePersons();
  const nameOf = usePersonNames();
  const [filter, setFilter] = useState("");
  const [creating, setCreating] = useState(false);
  const recent = useMemo(getRecentPersonIds, []);

  const identified = face.identifiedPersonId;
  const inferred = identified ? undefined : face.inferredIdentifiedPersonId;

  const found = useMemo(() => {
    const list = (persons ?? []).filter((person) => matches(filter, person.firstName, person.lastName, person.birthName));
    if (filter.trim()) return list;
    const rank = new Map(recent.map((id, index) => [id, index]));
    return [...list].sort((a, b) => (rank.get(a.id) ?? 99) - (rank.get(b.id) ?? 99));
  }, [persons, filter, recent]);

  /** The number of failures tells : the change itself never throws. */
  async function change(run: () => Promise<number>, success: string) {
    onClose();
    if ((await run()) === 0) {
      toast(success);
      onChanged?.();
    } else toast(also.length > 0 ? "Some faces were not changed" : "The face was not changed", { bad: true });
  }

  const identify = (personId: string, name = nameOf(personId)) => {
    pushRecentPersonId(personId);
    return change(() => actions.identify([face, ...also].map(({ faceId }) => ({ faceId, personId }))), also.length > 0 ? `${also.length + 1} faces identified as ${name}` : `Identified as ${name}`);
  };

  if (creating)
    return (
      <PersonEditor
        suggestedName={filter}
        onClose={() => setCreating(false)}
        onSaved={(person) => {
          setCreating(false);
          void identify(person.id, personName(person));
        }}
      />
    );

  return (
    <Sheet title={also.length > 0 ? `Who are these ${also.length + 1} faces?` : identified ? nameOf(identified) : "Who is this?"} onClose={onClose} size="medium" onSubmit={() => found.length === 1 && void identify(found[0].id)}>
      {also.length === 0 && <div className="face-editor-head">
        <img className="face-large" src={faceUrl(face)} alt="The face" />
        <div className="button-column">
          {inferred && (
            <>
              <button type="button" className="button primary" onClick={() => identify(inferred)}>
                <Icon name="check" size={18} /> {nameOf(inferred)}
              </button>
              <button type="button" className="button" onClick={() => change(() => (face.inferredIgnore ? actions.restore([face.faceId]) : actions.ignore([face.faceId])), face.inferredIgnore ? "Face restored" : "Face ignored")}>
                {face.inferredIgnore ? "Restore this suggestion" : `Not ${nameOf(inferred)}`}
              </button>
              {face.inferredIdentifiedPersonConfidence !== undefined && <small>{Math.round(face.inferredIdentifiedPersonConfidence * 100)}% sure</small>}
            </>
          )}
          {identified && (
            <>
              <button
                type="button"
                className="button"
                onClick={async () => {
                  if (await attempt(() => api.updatePersonFace(identified, face.faceId), "Could not choose this face", `Chosen as the face of ${nameOf(identified)}`)) void qc.invalidateQueries({ queryKey: ["persons"] });
                }}
              >
                Use as their picture
              </button>
              <button type="button" className="button" onClick={() => change(() => actions.unidentify(face.faceId), "Name removed")}>
                Remove the name
              </button>
            </>
          )}
          <button
            type="button"
            className="button danger-text"
            onClick={async () => {
              if (await confirmChoice({ title: "Delete this face?", text: "The photo stays, the face is no longer found on it.", action: "Delete face", danger: true })) await change(() => actions.remove(face.faceId), "Face deleted");
            }}
          >
            Delete the face
          </button>
        </div>
      </div>}
      <FilterField value={filter} onChange={setFilter} placeholder="Name of the person" />
      <ul className="person-choices">
        {found.slice(0, 80).map((person) => (
          <li key={person.id}>
            <button type="button" aria-pressed={person.id === identified} onClick={() => identify(person.id)}>
              <PersonFace person={person} />
              <span>
                {personName(person)}
                {person.birthDate && <small>{calendarDay(person.birthDate)}</small>}
              </span>
              {person.id === identified && <Icon name="check" size={20} />}
            </button>
          </li>
        ))}
        <li>
          <button type="button" onClick={() => setCreating(true)}>
            <span className="avatar">
              <Icon name="add" size={20} />
            </span>
            <span>{filter.trim() ? `Add “${filter.trim()}” as a new person` : "Add a new person"}</span>
          </button>
        </li>
      </ul>
    </Sheet>
  );
}
