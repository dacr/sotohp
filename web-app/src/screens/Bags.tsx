import { useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import type { Bag, Location } from "../lib/api-client";
import { matches, useBags } from "../lib/data";
import { fromLocalInputValue, toLocalInputValue } from "../lib/datetime";
import { bagTitle, day, plural } from "../lib/format";
import { useScreenState } from "../lib/prefs";
import { Link, replaceQuery, useRoute } from "../lib/router";
import { useApi } from "../lib/session";
import { useNarrow } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { KeywordsField } from "../ui/KeywordsField";
import { attempt, Empty, Field, FilterField, IconButton, LoadError, Sheet, Spinner } from "../ui/kit";
import { LazyLocationField } from "../ui/LazyLocationField";
import { OriginalImage } from "../ui/OriginalImage";
import { TopBar } from "../ui/Shell";
import { VirtualGrid } from "../ui/VirtualGrid";

/** The timeline at the photos of a bag. */
export const bagUrl = (bag: Bag) => `/?at=${encodeURIComponent(bag.timestamp ?? "")}&bag=${encodeURIComponent(bag.id)}`;

export function Bags() {
  const { data: bags, error, isFetching, refetch } = useBags();
  const { query } = useRoute();
  const narrow = useNarrow();
  const [remembered, setRemembered] = useScreenState("bags.filter", "");
  const [editing, setEditing] = useState<Bag | null>(null);
  const asked = query.get("q");
  const filter = asked ?? remembered;
  const setFilter = (value: string) => {
    setRemembered(value);
    if (asked !== null) replaceQuery({ q: undefined });
  };
  const found = (bags ?? []).filter((bag) => matches(filter, bag.name, bag.description, ...(bag.keywords ?? []), bag.timestamp?.slice(0, 4)));

  return (
    <>
      <TopBar title="Bags" subtitle={bags && plural(found.length, "bag")} actions={<IconButton icon="refresh" label="Read the bags again" disabled={isFetching} onClick={() => void refetch()} />}>
        <div className="top-bar-tools">
          <FilterField value={filter} onChange={setFilter} placeholder="Filter by name, year or keyword" />
        </div>
      </TopBar>
      {!bags && !error && <Spinner label="Loading the bags" />}
      {!bags && error && <LoadError what="the bags" error={error} retry={() => void refetch()} />}
      {bags && found.length === 0 && (
        <Empty icon="bags" title={filter ? "No bag matches" : "No bag yet"}>
          <p>{filter ? "Try fewer letters." : "Each folder of photos becomes a bag once synchronized."}</p>
        </Empty>
      )}
      <VirtualGrid count={found.length} minWidth={narrow ? 160 : 210} minColumns={2} gap={narrow ? 12 : 20} height={(width) => Math.round(width * 0.75) + 80}>
        {(index, box) => {
          const bag = found[index];
          return (
            <div key={bag.id} className="card bag" style={box}>
              <Link to={bagUrl(bag)} className="card-cover" title={bag.name}>
                <OriginalImage originalId={bag.originalId} size={box.width} icon="bags" />
              </Link>
              <div className="card-text">
                <Link to={bagUrl(bag)} title={bag.name}>
                  {bagTitle(bag.name)}
                </Link>
                <small>
                  {bag.location && <Icon name="map" size={14} aria-label="Has a location" />}
                  {day(bag.timestamp)}
                </small>
              </div>
              <IconButton icon="edit" size={20} label={`Edit ${bagTitle(bag.name)}`} className="card-action" onClick={() => setEditing(bag)} />
            </div>
          );
        }}
      </VirtualGrid>
      {editing && <BagEditor bag={editing} onClose={() => setEditing(null)} />}
    </>
  );
}

const isUrl = (text: string) => {
  try {
    return ["http:", "https:"].includes(new URL(text).protocol);
  } catch {
    return false;
  }
};

function BagEditor({ bag, onClose }: { bag: Bag; onClose: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const [name, setName] = useState(bag.name);
  const [description, setDescription] = useState(bag.description ?? "");
  const shownDate = toLocalInputValue(bag.timestamp);
  const [date, setDate] = useState(shownDate);
  const [publishedOn, setPublishedOn] = useState(bag.publishedOn ?? "");
  const [keywords, setKeywords] = useState(bag.keywords ?? []);
  const [location, setLocation] = useState<Location | null>(bag.location ?? null);
  const [busy, setBusy] = useState(false);
  const url = publishedOn.trim();
  const badUrl = url !== "" && !isUrl(url);

  async function submit() {
    if (!name.trim() || badUrl || busy) return;
    setBusy(true);
    const saved = await attempt(
      () =>
        api.updateBag(bag.id, {
          name: name.trim(),
          description: description.trim() || undefined,
          // its seconds are not shown : only sent when changed
          timestamp: date === shownDate ? bag.timestamp : fromLocalInputValue(date),
          publishedOn: url || undefined,
          location: location ?? undefined,
          keywords: keywords.length > 0 ? keywords : undefined,
        }),
      "The bag was not saved",
      "Bag saved"
    );
    setBusy(false);
    if (!saved) return;
    void qc.invalidateQueries({ queryKey: ["bags"] });
    onClose();
  }

  const dirty = name !== bag.name || description !== (bag.description ?? "") || date !== shownDate || publishedOn !== (bag.publishedOn ?? "") || keywords !== (bag.keywords ?? keywords) || location !== (bag.location ?? null);
  return (
    <Sheet
      title="Edit bag"
      size="large"
      dirty={dirty && !busy}
      onClose={onClose}
      onSubmit={submit}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={!name.trim() || badUrl || busy}>
            Save
          </button>
        </>
      }
    >
      <div className="form-columns">
        <div>
          <Field label="Name" error={name.trim() ? undefined : "A bag needs a name."}>
            <input value={name} onChange={(event) => setName(event.target.value)} />
          </Field>
          <Field label="Description">
            <textarea rows={3} value={description} onChange={(event) => setDescription(event.target.value)} />
          </Field>
          <Field label="Date and time">
            <input type="datetime-local" value={date} onChange={(event) => setDate(event.target.value)} />
          </Field>
          <Field label="Published on" error={badUrl ? "Write a whole address, starting with https://" : undefined}>
            <input type="url" inputMode="url" placeholder="https://example.com/album" value={publishedOn} onChange={(event) => setPublishedOn(event.target.value)} />
          </Field>
          <KeywordsField value={keywords} onChange={setKeywords} />
        </div>
        <LazyLocationField value={location} onChange={setLocation} />
      </div>
    </Sheet>
  );
}
