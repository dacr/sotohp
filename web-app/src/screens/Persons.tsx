import { useQueryClient } from "@tanstack/react-query";
import { useMemo, useState } from "react";
import type { DetectedFace, Person as PersonData } from "../lib/api-client";
import { compareText, matches, personName, useInferredFaces, usePersonFaces, usePersonNames, usePersons } from "../lib/data";
import { calendarDay, count, plural } from "../lib/format";
import { usePref, useScreenState } from "../lib/prefs";
import { Link, navigate, replaceQuery, useRoute } from "../lib/router";
import { useApi } from "../lib/session";
import { useNarrow } from "../ui/hooks";
import { DecideAll, FaceWall, useWallSize, WallSizeButtons } from "../ui/FaceWall";
import { Icon } from "../ui/icons";
import { attempt, confirmChoice, Empty, FilterField, IconButton, LoadError, MenuSheet, Segmented, Spinner } from "../ui/kit";
import { TopBar } from "../ui/Shell";
import { PersonFace } from "../viewer/FaceEditor";
import { PersonEditor } from "./PersonEditor";

export function Persons() {
  const { data: persons, error, refetch } = usePersons();
  const { data: inferred } = useInferredFaces();
  const [filter, setFilter] = useScreenState("persons.filter", "");
  const [adding, setAdding] = useState(false);

  const waiting = useMemo(() => {
    const counts = new Map<string, number>();
    for (const face of inferred ?? []) if (!face.inferredIgnore) counts.set(face.inferredIdentifiedPersonId!, (counts.get(face.inferredIdentifiedPersonId!) ?? 0) + 1);
    return counts;
  }, [inferred]);
  const total = [...waiting.values()].reduce((sum, n) => sum + n, 0);
  const found = (persons ?? []).filter((person) => matches(filter, person.firstName, person.lastName, person.birthName, person.description));

  return (
    <>
      <TopBar title="Persons" subtitle={persons && plural(persons.length, "person")} actions={<IconButton icon="add" label="Add a person" onClick={() => setAdding(true)} />}>
        <div className="top-bar-tools">
          <FilterField value={filter} onChange={setFilter} placeholder="Filter by name or description" />
          <Link to="/persons/to-confirm" className="button">
            <Icon name="face" size={20} /> {inferred ? `${count(total)} to confirm` : "To confirm"}
          </Link>
        </div>
      </TopBar>
      {!persons && !error && <Spinner label="Loading the persons" />}
      {!persons && error && <LoadError what="the persons" error={error} retry={() => void refetch()} />}
      {persons && found.length === 0 && (
        <Empty icon="persons" title={filter ? "Nobody by that name" : "Nobody yet"}>
          <p>{filter ? "Try fewer letters, or add this person." : "Add the persons you know, then name the faces on your photos."}</p>
          <button type="button" className="button primary" onClick={() => setAdding(true)}>
            Add a person
          </button>
        </Empty>
      )}
      <ul className="person-grid">
        {found.map((person) => (
          <li key={person.id}>
            <Link to={`/persons/${person.id}`} title={person.description}>
              <PersonFace person={person} size={104} />
              <strong>{personName(person)}</strong>
              {person.birthDate && <small>{calendarDay(person.birthDate)}</small>}
              {waiting.has(person.id) && <span className="count-badge">{count(waiting.get(person.id)!)}</span>}
            </Link>
          </li>
        ))}
      </ul>
      {adding && (
        <PersonEditor
          suggestedName={filter}
          onClose={() => setAdding(false)}
          onSaved={(person) => {
            setAdding(false);
            navigate(`/persons/${person.id}`);
          }}
        />
      )}
    </>
  );
}

type View = "confirmed" | "to-confirm" | "ignored";
const newestFirst = (a: DetectedFace, b: DetectedFace) => Date.parse(b.timestamp) - Date.parse(a.timestamp);

export function Person({ personId }: { personId: string }) {
  const api = useApi();
  const qc = useQueryClient();
  const { query } = useRoute();
  const { data: persons } = usePersons();
  const { data: faces, error, refetch } = usePersonFaces(personId);
  const [menu, setMenu] = useState(false);
  const narrow = useNarrow();
  const { larger, smaller } = useWallSize();
  const [editing, setEditing] = useState<PersonData | null>(null);
  const person = persons?.find((candidate) => candidate.id === personId);

  const views = useMemo(() => {
    const sorted = [...(faces ?? [])].sort(newestFirst);
    return {
      confirmed: sorted.filter((face) => face.identifiedPersonId),
      "to-confirm": sorted.filter((face) => !face.identifiedPersonId && !face.inferredIgnore),
      ignored: sorted.filter((face) => !face.identifiedPersonId && face.inferredIgnore),
    } satisfies Record<View, DetectedFace[]>;
  }, [faces]);
  const view = (query.get("view") as View | null) ?? "confirmed";
  const shown = views[view] ?? views.confirmed;

  async function remove() {
    if (!person) return;
    if (!(await confirmChoice({ title: `Delete ${personName(person)}?`, text: `${plural(views.confirmed.length, "face")} will no longer have a name. The photos stay.`, action: "Delete person", danger: true }))) return;
    if (await attempt(() => api.deletePerson(personId), "The person was not deleted", "Person deleted")) {
      void qc.invalidateQueries({ queryKey: ["persons"] });
      navigate("/persons", { replace: true });
    }
  }

  return (
    <>
      <TopBar
        back="/persons"
        documentTitle={person && personName(person)}
        title={
          <span className="person-title">
            {person && <PersonFace person={person} size={48} />}
            <span>
              {person ? personName(person) : "Person"}
              <small>{[person?.birthName && `Born ${person.birthName}`, calendarDay(person?.birthDate), person?.description].filter(Boolean).join(", ")}</small>
            </span>
          </span>
        }
        actions={
          <>
            {!narrow && <WallSizeButtons />}
            <IconButton icon="more" label="More" onClick={() => setMenu(true)} />
          </>
        }
      >
        <div className="top-bar-tools">
          <Segmented
            label="Faces"
            value={view}
            onChange={(next) => replaceQuery({ view: next === "confirmed" ? undefined : next })}
            options={[
              { value: "confirmed", label: `Confirmed ${faces ? count(views.confirmed.length) : ""}` },
              { value: "to-confirm", label: `To confirm ${faces ? count(views["to-confirm"].length) : ""}` },
              { value: "ignored", label: `Ignored ${faces ? count(views.ignored.length) : ""}` },
            ]}
          />
          {view === "to-confirm" && <DecideAll faces={shown} />}
        </div>
      </TopBar>
      {!faces && !error && <Spinner label="Loading the faces" />}
      {!faces && error && <LoadError what="the faces" error={error} retry={() => void refetch()} />}
      {faces && shown.length === 0 && (
        <Empty icon="face" title={view === "confirmed" ? "No face yet" : view === "ignored" ? "Nothing ignored" : "Nothing to confirm"}>
          <p>{view === "confirmed" ? "Name this person on a photo, or confirm the suggested faces." : view === "ignored" ? "The suggestions you set aside show up here." : "New suggestions come with the face inference, started from Settings."}</p>
        </Empty>
      )}
      {shown.length > 0 && <FaceWall key={view} id={`person:${personId}:${view}`} faces={shown} deciding={view !== "confirmed"} />}
      {menu && person && (
        <MenuSheet
          title={personName(person)}
          onClose={() => setMenu(false)}
          items={[
            { icon: "edit", label: "Edit", onSelect: () => setEditing(person) },
            { icon: "search", label: "Search their photos", onSelect: () => navigate(`/search?q=${encodeURIComponent(personName(person))}`) },
            narrow && !!larger && { icon: "zoomIn", label: "Larger faces", onSelect: larger },
            narrow && !!smaller && { icon: "zoomOut", label: "Smaller faces", onSelect: smaller },
            { icon: "trash", label: "Delete this person", danger: true, onSelect: () => void remove() },
          ]}
        />
      )}
      {editing && <PersonEditor person={editing} onClose={() => setEditing(null)} onSaved={() => setEditing(null)} />}
    </>
  );
}

type Sort = "person" | "personConfidence" | "confidence" | "date";

/** Every suggestion of the face inference, whoever the person is. */
export function FacesToConfirm() {
  const { data: faces, error, refetch } = useInferredFaces();
  const nameOf = usePersonNames();
  const [filter, setFilter] = useScreenState("toConfirm.filter", "");
  const [ignored, setIgnored] = useScreenState("toConfirm.ignored", false);
  const [sort, setSort] = usePref<Sort>("app.toConfirm.sort", "person");

  const shown = useMemo(() => {
    const confidence = (face: DetectedFace) => face.inferredIdentifiedPersonConfidence ?? 0;
    const names = new Map<string, string>();
    const name = (face: DetectedFace) => {
      const id = face.inferredIdentifiedPersonId!;
      if (!names.has(id)) names.set(id, nameOf(id));
      return names.get(id)!;
    };
    const orders: Record<Sort, (a: DetectedFace, b: DetectedFace) => number> = {
      person: (a, b) => compareText(name(a), name(b)) || newestFirst(a, b),
      personConfidence: (a, b) => compareText(name(a), name(b)) || confidence(b) - confidence(a),
      confidence: (a, b) => confidence(b) - confidence(a),
      date: (a, b) => Date.parse(b.inferredTimestamp ?? "0") - Date.parse(a.inferredTimestamp ?? "0"),
    };
    return (faces ?? []).filter((face) => !!face.inferredIgnore === ignored && matches(filter, name(face))).sort(orders[sort]);
  }, [faces, filter, ignored, sort, nameOf]);

  return (
    <>
      <TopBar back="/persons" title="Faces to confirm" subtitle={faces && plural(shown.length, "face")} actions={<WallSizeButtons />}>
        <div className="top-bar-tools">
          <FilterField value={filter} onChange={setFilter} placeholder="Filter by name" />
          <select className="select" aria-label="Order" value={sort} onChange={(event) => setSort(event.target.value as Sort)}>
            <option value="person">By person, newest first</option>
            <option value="personConfidence">By person, surest first</option>
            <option value="confidence">Surest first</option>
            <option value="date">Latest suggestions first</option>
          </select>
          <Segmented
            label="Faces"
            value={ignored ? "ignored" : "waiting"}
            onChange={(value) => setIgnored(value === "ignored")}
            options={[
              { value: "waiting", label: "Waiting" },
              { value: "ignored", label: "Ignored" },
            ]}
          />
          {!ignored && <DecideAll faces={shown} />}
        </div>
      </TopBar>
      {!faces && !error && <Spinner label="Looking for the suggestions" />}
      {!faces && error && <LoadError what="the suggestions" error={error} retry={() => void refetch()} />}
      {faces && shown.length === 0 && (
        <Empty icon="face" title={filter ? "No suggestion for that name" : ignored ? "Nothing ignored" : "Nothing to confirm"}>
          <p>New suggestions come with the face inference, started from Settings.</p>
        </Empty>
      )}
      {shown.length > 0 && <FaceWall key={String(ignored)} id={`to-confirm:${ignored}`} faces={shown} deciding names />}
    </>
  );
}
