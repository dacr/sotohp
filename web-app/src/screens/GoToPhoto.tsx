import { useState } from "react";
import { useApi, useTimelineStore } from "../lib/session";
import { navigate } from "../lib/router";
import type { TimelineStore } from "../lib/timeline-store";
import { Field, Sheet, toast } from "../ui/kit";
import { openPhoto } from "../viewer/source";

export async function goToRandomPhoto(store: TimelineStore) {
  await store.load();
  if (store.total === 0) return;
  const index = Math.floor(Math.random() * store.total);
  const media = await store.at(index).catch(() => undefined);
  if (media) openPhoto({ kind: "timeline", index }, media.accessKey);
  else toast("Could not open a photo", { bad: true });
}

const LAST_PHOTO = "viewer.lastMediaAccessKey"; // shared with the classic interface, a plain text there
export function rememberPhoto(accessKey: string) {
  try {
    localStorage.setItem(LAST_PHOTO, accessKey);
  } catch {
    /* best-effort */
  }
}
export function lastPhoto(): string | null {
  try {
    return localStorage.getItem(LAST_PHOTO);
  } catch {
    return null;
  }
}

/** Opens a photo known by its access key, wherever it is in the timeline. */
export async function openInTimeline(store: TimelineStore, accessKey: string) {
  const index = await store.locate(accessKey).catch(() => null);
  if (index === null) toast("This photo is no longer in the collection", { bad: true });
  else openPhoto({ kind: "timeline", index }, accessKey);
}

/** A date to scroll to, or the id of a photo to open. */
export function GoToPhotoSheet({ onClose, idOnly }: { onClose: () => void; idOnly?: boolean }) {
  const api = useApi();
  const store = useTimelineStore();
  const [date, setDate] = useState("");
  const [id, setId] = useState("");
  const [error, setError] = useState<string>();

  async function submit() {
    if (id.trim()) {
      const accessKey = await api
        .getState(id.trim())
        .then((state) => state.mediaAccessKey)
        .catch(() => undefined);
      if (!accessKey) return setError("No photo has this id.");
      onClose();
      await openInTimeline(store, accessKey);
    } else if (date) {
      onClose();
      navigate(`/?at=${encodeURIComponent(new Date(`${date}T23:59:59`).toISOString())}`);
    }
  }

  return (
    <Sheet
      title={idOnly ? "Go to a photo" : "Go to a date or a photo"}
      size="small"
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={!date && !id.trim()}>
            Go
          </button>
        </>
      }
    >
      {!idOnly && (
        <Field label="Date">
          <input type="date" value={date} onChange={(event) => setDate(event.target.value)} />
        </Field>
      )}
      <Field label="Photo id" error={error} hint="The id shown in the details of a photo">
        <input
          value={id}
          autoComplete="off"
          autoCapitalize="none"
          spellCheck={false}
          onChange={(event) => {
            setId(event.target.value);
            setError(undefined);
          }}
        />
      </Field>
    </Sheet>
  );
}
