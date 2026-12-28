import { useState } from "react";
import type { Location, Media } from "../lib/api-client";
import { updateBodyOf, useMediaActions } from "../lib/data";
import { fromLocalInputValue, toLocalInputValue } from "../lib/datetime";
import { KeywordsField } from "../ui/KeywordsField";
import { attempt, Field, Sheet } from "../ui/kit";
import { LazyLocationField } from "../ui/LazyLocationField";

export function MediaEditor({ media, onClose, onSaved }: { media: Media; onClose: () => void; onSaved?: () => void }) {
  const { save } = useMediaActions();
  const known = media.shootDateTime || media.original.cameraShootDateTime;
  const [description, setDescription] = useState(media.description ?? "");
  const [date, setDate] = useState(toLocalInputValue(known, true));
  const [keywords, setKeywords] = useState(media.keywords ?? []);
  const [location, setLocation] = useState<Location | null>(media.userDefinedLocation ?? null);
  const [edited, setEdited] = useState(false);
  const [busy, setBusy] = useState(false);

  // As in the classic interface : the seconds of the camera go once anything else is edited, and a date left alone is
  // sent back exactly as it came.
  const editOther = () => {
    setEdited(true);
    setDate((old) => (old.length >= 19 ? `${old.slice(0, 17)}00` : old));
  };

  async function submit() {
    if (busy) return;
    setBusy(true);
    const saved = await attempt(
      () =>
        save(media, {
          ...updateBodyOf(media),
          description: description.trim() || undefined,
          shootDateTime: edited ? fromLocalInputValue(date) : known,
          keywords,
          userDefinedLocation: location ?? undefined,
        }),
      "The photo was not saved",
      "Photo saved"
    );
    setBusy(false);
    if (!saved) return;
    onClose();
    onSaved?.();
  }

  return (
    <Sheet
      title="Edit photo"
      size="large"
      dirty={edited && !busy}
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={busy}>
            Save
          </button>
        </>
      }
    >
      <div className="form-columns">
        <div>
          <Field label="Description">
            <textarea
              rows={3}
              value={description}
              onChange={(event) => {
                setDescription(event.target.value);
                editOther();
              }}
            />
          </Field>
          <Field label="Date and time">
            <input
              type="datetime-local"
              step={1}
              value={date}
              onChange={(event) => {
                setDate(event.target.value);
                setEdited(true);
              }}
            />
          </Field>
          <KeywordsField
            value={keywords}
            onChange={(next) => {
              setKeywords(next);
              editOther();
            }}
          />
        </div>
        <LazyLocationField
          value={location}
          photoLocation={media.original.location}
          fallback={media.location ?? media.bag?.location}
          onChange={(next) => {
            setLocation(next);
            editOther();
          }}
        />
      </div>
    </Sheet>
  );
}
