import { useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import type { Person } from "../lib/api-client";
import { useApi } from "../lib/session";
import { Field, reportFailure, Sheet, toast } from "../ui/kit";

const dayOf = (iso: string | undefined) => (iso ? iso.slice(0, 10) : "");
export const isoDay = (day: string) => (day ? `${day}T00:00:00Z` : undefined);

/** Creates a person, or changes an existing one. */
export function PersonEditor({ person, suggestedName, onClose, onSaved }: { person?: Person; suggestedName?: string; onClose: () => void; onSaved: (person: Person) => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const [first = "", ...rest] = (suggestedName ?? "").trim().split(/\s+/);
  const [firstName, setFirstName] = useState(person?.firstName ?? first);
  const [lastName, setLastName] = useState(person?.lastName ?? rest.join(" "));
  const [birthName, setBirthName] = useState(person?.birthName ?? "");
  const [birthDate, setBirthDate] = useState(dayOf(person?.birthDate));
  const [email, setEmail] = useState(person?.email ?? "");
  const [description, setDescription] = useState(person?.description ?? "");
  const [busy, setBusy] = useState(false);
  const valid = firstName.trim() !== "" && lastName.trim() !== "";

  async function submit() {
    if (!valid || busy) return;
    setBusy(true);
    const body = {
      firstName: firstName.trim(),
      lastName: lastName.trim(),
      birthName: birthName.trim() || undefined,
      birthDate: isoDay(birthDate),
      email: email.trim() || undefined,
      description: description.trim() || undefined,
    };
    try {
      let saved: Person;
      if (person) {
        await api.updatePerson(person.id, { ...body, chosenFaceId: person.chosenFaceId });
        saved = { ...person, ...body };
      } else saved = await api.createPerson(body);
      await qc.invalidateQueries({ queryKey: ["persons"] });
      toast(person ? "Person saved" : `${body.firstName} ${body.lastName} added`);
      onSaved(saved);
    } catch (error) {
      reportFailure(error, "The person was not saved");
      setBusy(false);
    }
  }

  return (
    <Sheet
      title={person ? "Edit person" : "Add a person"}
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={!valid || busy}>
            {person ? "Save" : "Add"}
          </button>
        </>
      }
    >
      <div className="form-pair">
        <Field label="First name">
          <input required autoComplete="off" value={firstName} onChange={(event) => setFirstName(event.target.value)} />
        </Field>
        <Field label="Last name">
          <input required autoComplete="off" value={lastName} onChange={(event) => setLastName(event.target.value)} />
        </Field>
        <Field label="Birth name">
          <input autoComplete="off" value={birthName} onChange={(event) => setBirthName(event.target.value)} />
        </Field>
        <Field label="Birth date">
          <input type="date" value={birthDate} onChange={(event) => setBirthDate(event.target.value)} />
        </Field>
      </div>
      <Field label="Email">
        <input type="email" autoComplete="off" value={email} onChange={(event) => setEmail(event.target.value)} />
      </Field>
      <Field label="Description">
        <textarea rows={3} value={description} onChange={(event) => setDescription(event.target.value)} />
      </Field>
    </Sheet>
  );
}
