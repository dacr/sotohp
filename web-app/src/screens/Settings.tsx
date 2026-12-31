import { useQueryClient } from "@tanstack/react-query";
import { useState, type ReactNode } from "react";
import { HttpError, UnlockRefusedError, type OperationStatus, type Owner, type Store, type SynchronizeRun, type SynchronizeStatus } from "../lib/api-client";
import { personName, useOperations, useOwners, useStores, useSync } from "../lib/data";
import { calendarDay, count, dateTime, plural } from "../lib/format";
import { readPref, usePref } from "../lib/prefs";
import { Link } from "../lib/router";
import { useApi, useSession } from "../lib/session";
import { ago, analysisDone, analysisPercent, compactDuration, processingPercent, secondsSince, syncTone } from "../lib/sync-status";
import { WritesLockedError, writeLockChanged } from "../lib/write-lock";
import { useNow } from "../ui/hooks";
import { Icon } from "../ui/icons";
import { attempt, Field, IconButton, reportFailure, Segmented, Sheet, toast } from "../ui/kit";
import { OriginalImage } from "../ui/OriginalImage";
import { TopBar } from "../ui/Shell";
import { askPin, until, useLockAgain, useWriteLock } from "../ui/Unlock";
import { isoDay } from "./PersonEditor";

export function Settings() {
  const { refused } = useSync();
  return (
    <>
      <TopBar title="Settings" />
      <div className="settings">
        {!refused && <Synchronization />}
        {!refused && <Operations />}
        <div className="settings-column">
          <Stores />
          <Owners />
        </div>
        <div className="settings-column">
          <Modifications />
          <ThisDevice />
        </div>
      </div>
    </>
  );
}

function Section({ title, about, action, children }: { title: string; about?: string; action?: ReactNode; children: ReactNode }) {
  return (
    <section className="setting">
      <header>
        <h2>{title}</h2>
        {action}
      </header>
      {about && <p className="muted">{about}</p>}
      {children}
    </section>
  );
}

// -- synchronization ----------------------------------------------------------------------------------------------------

const started = (runs: { addedThoseLastDays?: number }) => (runs.addedThoseLastDays ? `Quick one, last ${plural(runs.addedThoseLastDays, "day")}` : "Full one");
const percentText = (percent: number | null) => (percent === null ? "" : ` (${percent.toFixed(percent < 10 ? 1 : 0)}%)`);
/** Said only once there is enough to say something. */
const perMinute = (done: number, seconds: number) => (seconds >= 3 && done > 0 ? Math.round((done / seconds) * 60) : null);

function Synchronization() {
  const { status, unreachable, start, stop } = useSync();
  const [mode, setMode] = usePref<"quick" | "full">("app.sync.mode", "quick");
  const [days, setDays] = usePref("app.sync.days", readPref("settings.syncDays", 20));
  const running = !!status?.running;
  const now = useNow(running ? 1000 : 30_000);
  const problems = status?.problems ?? [];

  const run = async (change: () => Promise<unknown>, failure: string) => {
    try {
      await change();
    } catch (error) {
      reportFailure(error, failure);
    }
  };

  return (
    <Section title="Synchronization" about="Finds the new photos of your stores and makes them searchable, then the AI models look for faces, objects and likenesses and describe them.">
      {!running && (
        <div className="sync-start">
          <Segmented
            label="Files looked at"
            value={mode}
            onChange={setMode}
            options={[
              { value: "quick", label: "Recent files" },
              { value: "full", label: "Every file" },
            ]}
          />
          {mode === "quick" && (
            <label className="inline-field">
              Changed in the last
              <input type="number" inputMode="numeric" min={1} step={1} list="sync-days" value={days || ""} onChange={(event) => setDays(Math.max(0, Math.floor(Number(event.target.value))))} />
              days
              <datalist id="sync-days">
                <option value="7" />
                <option value="20" />
                <option value="42" />
              </datalist>
            </label>
          )}
          <button type="button" className="button primary" disabled={!status || start.isPending || (mode === "quick" && !days)} onClick={() => run(() => start.mutateAsync(mode === "quick" ? days : undefined), "The synchronization did not start")}>
            <Icon name="refresh" size={18} /> Synchronize
          </button>
        </div>
      )}
      {unreachable && <p className="notice bad">The server does not answer. It is asked again every 15 seconds.</p>}
      {status && running && (
        <>
          <div className="run-line">
            <span className={`dot ${syncTone(status)}`} />
            <strong>{status.phase === "stopping" ? "Stopping" : "Running"}</strong>
            <span>
              {started(status)}, for {compactDuration(secondsSince(status.startedAt, now))}
            </span>
            <button type="button" className="button small" disabled={stop.isPending || status.phase === "stopping"} onClick={() => run(() => stop.mutateAsync(), "The synchronization did not stop")}>
              <Icon name="stop" size={16} /> Stop
            </button>
          </div>
          {status.phase === "stopping" && <p className="muted">The photo in progress is finished first. The others wait for the next synchronization.</p>}
          <SyncSteps status={status} now={now} />
          {(status.unavailableSteps ?? []).map((step) => (
            <p key={step} className="notice">
              {step} is left out of this run: its server looks down. The next synchronization catches up.
            </p>
          ))}
        </>
      )}
      {status?.lastRun ? <LastSync run={status.lastRun} now={now} /> : status && !running && <p className="muted">No synchronization since the server started.</p>}
      {problems.length > 0 && (
        <details className="problems" open={running}>
          <summary>
            {plural(status!.problemCount, "problem")} {running ? "so far" : "in the last run"}
            {status!.problemCount > problems.length && `, the latest ${problems.length} below`}
          </summary>
          <ul>
            {problems.map((problem, index) => (
              <li key={`${problem.at}-${index}`}>
                <time>{new Date(problem.at).toLocaleTimeString()}</time> {problem.message}
                {problem.path && <small className="path">{problem.path}</small>}
              </li>
            ))}
          </ul>
        </details>
      )}
    </Section>
  );
}

function SyncSteps({ status, now }: { status: SynchronizeStatus; now: number }) {
  const stage = status.analysisStartedAt ? 2 : status.processingStartedAt ? 1 : 0;
  const processed = processingPercent(status);
  const analysed = analysisPercent(status);
  const scanRate = stage === 0 ? perMinute(status.checkedCount, secondsSince(status.startedAt, now)) : null;
  const processRate = stage === 1 ? perMinute(status.processedCount, secondsSince(status.processingStartedAt, now)) : null;
  const step = status.analysisStep;
  const facts = (list: (string | false | null)[]) => (
    <ul className="facts">
      {list.filter(Boolean).map((fact) => (
        <li key={fact as string}>{fact}</li>
      ))}
    </ul>
  );
  const state = (index: number) => (index < stage ? "done" : index === stage ? "active" : "waiting");
  const left = status.remainingSeconds != null && `About ${compactDuration(status.remainingSeconds)} left`;
  const current = status.currentMedia && (
    <p className="current">
      <Link to={`/photo/${status.currentMedia.accessKey}`}>Open the current photo</Link>
      <small className="path">{status.currentMedia.path}</small>
    </p>
  );
  return (
    <ol className="steps">
      <li className={state(0)}>
        <h3>Look through the stores</h3>
        {facts([
          plural(status.checkedCount, "file"),
          `${count(status.toProcessCount)} new`,
          status.movedCount > 0 && `${count(status.movedCount)} moved`,
          status.unreadableCount > 0 && `${count(status.unreadableCount)} unreadable`,
          scanRate !== null && `${count(scanRate)} a minute`,
          stage === 0 && !!status.currentStore && `Store ${status.storeIndex} of ${status.storeCount}: ${status.currentStore}`,
        ])}
      </li>
      <li className={state(1)}>
        <h3>Make the new photos searchable</h3>
        {stage === 0 && <p className="muted">Small images, places and search, without any AI model.</p>}
        {stage === 1 && <progress max={100} value={processed ?? 0} />}
        {stage >= 1 && facts([`${count(status.processedCount)} of ${count(status.toProcessCount)}${stage === 1 ? percentText(processed) : ""}`, `${count(status.indexedCount)} searchable`, stage === 1 && left, processRate !== null && `${count(processRate)} a minute`])}
        {stage === 1 && current}
      </li>
      <li className={state(2)}>
        <h3>Analyse them with the AI models</h3>
        {stage < 2 ? (
          <p className="muted">Faces, objects, likeness and descriptions, one model after the other.</p>
        ) : (
          <>
            <progress max={100} value={analysed ?? 0} />
            {facts([
              `${count(analysisDone(status))} of ${count(status.toAnalyseCount)}${percentText(analysed)}`,
              left,
              !!step && `${step.name}: ${count(step.processedCount)} of ${count(step.totalCount)}, model ${step.index} of ${step.count}`,
              status.analysisDeferredCount > 0 && `${count(status.analysisDeferredCount)} left for the next synchronization`,
            ])}
            {current}
          </>
        )}
      </li>
    </ol>
  );
}

const outcomes: Record<string, [label: string, tone: string]> = { failed: ["Failed", "bad"], stopped: ["Stopped", "warn"] };
const outcomeOf = (outcome: string): [string, string] => outcomes[outcome] ?? ["Completed", "ok"];
const tookSeconds = (run: { startedAt: string; finishedAt: string }) => (Date.parse(run.finishedAt) - Date.parse(run.startedAt)) / 1000;

function LastSync({ run, now }: { run: SynchronizeRun; now: number }) {
  const [label, tone] = outcomeOf(run.outcome);
  return (
    <div className="last-run">
      <div className="run-line">
        <span className={`dot ${tone === "ok" && run.problemCount > 0 ? "warn" : tone}`} />
        <strong>{label}</strong>
        <span title={dateTime(run.finishedAt, true)}>
          {ago(run.finishedAt, now)}, in {compactDuration(tookSeconds(run))}
        </span>
      </div>
      <ul className="facts">
        <li>{started(run)}</li>
        <li>{plural(run.checkedCount, "file")}</li>
        <li>
          {count(run.processedCount)} of {count(run.toProcessCount)} new ones added
        </li>
        {run.toAnalyseCount > 0 && (
          <li>
            {count(run.analysedCount)} of {count(run.toAnalyseCount)} analysed
          </li>
        )}
        {run.analysisDeferredCount > 0 && <li>{count(run.analysisDeferredCount)} left to analyse</li>}
        {run.movedCount > 0 && <li>{count(run.movedCount)} moved</li>}
      </ul>
      {run.failure && <p className="notice bad">{run.failure}</p>}
    </div>
  );
}

// -- operations -----------------------------------------------------------------------------------------------------------

const purposes: Record<string, string> = {
  "face-inference": "Suggests who the unnamed faces are, from the ones you named. Run it after naming new faces, then confirm its suggestions in Persons.",
  "face-clustering": "Groups the faces that look alike, to name many of them at once. Run it after adding many photos or naming faces.",
  "media-clustering": "Groups the photos that look alike: bursts, near duplicates, the same scene. Run it after adding many photos.",
};

function Operations() {
  const api = useApi();
  const qc = useQueryClient();
  const { data: operations, error } = useOperations();
  const busy = !!operations?.some((operation) => operation.running);
  const now = useNow(busy ? 1000 : 30_000);

  async function run(change: () => Promise<unknown>, failure: string) {
    try {
      await change();
    } catch (reason) {
      if (reason instanceof HttpError && reason.status === 409) toast("Another operation is running. Start this one once it is done.");
      else reportFailure(reason, failure);
    }
    void qc.invalidateQueries({ queryKey: ["operations"] });
  }

  return (
    <Section title="Faces and likeness" about="Long operations over the whole collection, one at a time. You can go on using sotohp meanwhile.">
      {!operations && error && <p className="notice bad">The operations could not be read.</p>}
      {operations?.map((operation) => (
        <Operation key={operation.kind} operation={operation} busy={busy} now={now} onStart={() => run(() => api.operationStart(operation.kind), "The operation did not start")} onStop={() => run(() => api.operationStop(operation.kind), "The operation did not stop")} />
      ))}
    </Section>
  );
}

function Figures({ figures }: { figures?: { label: string; value: string }[] }) {
  if (!figures?.length) return null;
  return (
    <dl className="figures">
      {figures.map((figure) => (
        <div key={figure.label}>
          <dt>{figure.label}</dt>
          <dd>{figure.value}</dd>
        </div>
      ))}
    </dl>
  );
}

function Operation({ operation, busy, now, onStart, onStop }: { operation: OperationStatus; busy: boolean; now: number; onStart: () => void; onStop: () => void }) {
  const { snapshot, lastRun, running } = operation;
  const percent = snapshot && snapshot.total > 0 ? Math.min(100, (100 * snapshot.done) / snapshot.total) : null;
  const [label, tone] = lastRun ? outcomeOf(lastRun.outcome) : ["", ""];
  return (
    <article className="operation">
      <div className="run-line">
        <h3>{operation.title}</h3>
        {running ? (
          <button type="button" className="button small" disabled={operation.stopping} onClick={onStop}>
            <Icon name="stop" size={16} /> {operation.stopping ? "Stopping" : "Stop"}
          </button>
        ) : (
          <button type="button" className="button small" disabled={busy} onClick={onStart}>
            <Icon name="play" size={16} /> Start
          </button>
        )}
      </div>
      <p className="muted">{purposes[operation.kind]}</p>
      {running && snapshot && (
        <>
          <progress max={100} {...(percent === null ? {} : { value: percent })} />
          <p>
            {snapshot.phase}
            {percent !== null && `, ${count(snapshot.done)} of ${count(snapshot.total)}${percentText(percent)}`}
            {operation.startedAt && `, for ${compactDuration(secondsSince(operation.startedAt, now))}`}
          </p>
          <Figures figures={snapshot.figures} />
        </>
      )}
      {!running && lastRun && (
        <>
          <div className="run-line">
            <span className={`dot ${tone}`} />
            <strong>{label}</strong>
            <span title={dateTime(lastRun.finishedAt, true)}>
              {ago(lastRun.finishedAt, now)}, in {compactDuration(tookSeconds(lastRun))}
            </span>
          </div>
          <Figures figures={lastRun.snapshot.figures} />
          {lastRun.failure && <p className="notice bad">{lastRun.failure}</p>}
        </>
      )}
      {!running && (!lastRun || lastRun.outcome !== "completed") && <p>{operation.lastCompletedAt ? `Last completed ${dateTime(operation.lastCompletedAt)}` : "Never completed"}</p>}
    </article>
  );
}

// -- stores and owners ------------------------------------------------------------------------------------------------------

function Stores() {
  const { data: stores } = useStores();
  const { data: owners } = useOwners();
  const [edited, setEdited] = useState<Store | "new" | null>(null);
  return (
    <Section title="Stores" about="The folders your photos are looked for in." action={<IconButton icon="add" label="Add a store" onClick={() => setEdited("new")} />}>
      <ul className="rows">
        {stores?.map((store) => {
          const owner = owners?.find((candidate) => candidate.id === store.ownerId);
          return (
            <li key={store.id}>
              <button type="button" onClick={() => setEdited(store)}>
                <Icon name="drive" />
                <span>
                  {store.name || store.baseDirectory}
                  <small className="path">{store.name && store.baseDirectory}</small>
                  {owner && <small>{personName(owner)}</small>}
                </span>
                <Icon name="edit" size={18} />
              </button>
            </li>
          );
        })}
        {stores?.length === 0 && <li className="muted">No store yet. Add the folder holding your photos, then synchronize.</li>}
      </ul>
      {edited && owners && <StoreEditor store={edited === "new" ? undefined : edited} owners={owners} onClose={() => setEdited(null)} />}
    </Section>
  );
}

function StoreEditor({ store, owners, onClose }: { store?: Store; owners: Owner[]; onClose: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const [name, setName] = useState(store?.name ?? "");
  const [baseDirectory, setBaseDirectory] = useState(store?.baseDirectory ?? "");
  const [ownerId, setOwnerId] = useState(store?.ownerId ?? (owners.length === 1 ? owners[0].id : ""));
  const [includeMask, setIncludeMask] = useState(store?.includeMask ?? "");
  const [ignoreMask, setIgnoreMask] = useState(store?.ignoreMask ?? "");
  const valid = baseDirectory.trim() !== "" && ownerId !== "";

  async function submit() {
    if (!valid) return;
    const saved = await attempt(
      () =>
        store
          ? // an emptied field is sent empty, as the classic interface does
            api.updateStore(store.id, { name, baseDirectory: baseDirectory.trim(), includeMask, ignoreMask })
          : api.createStore({ name: name.trim() || undefined, ownerId, baseDirectory: baseDirectory.trim(), includeMask: includeMask.trim() || undefined, ignoreMask: ignoreMask.trim() || undefined }),
      "The store was not saved",
      store ? "Store saved" : "Store added"
    );
    if (!saved) return;
    void qc.invalidateQueries({ queryKey: ["stores"] });
    onClose();
  }

  return (
    <EditorSheet title={store ? "Edit store" : "Add a store"} action={store ? "Save" : "Add"} valid={valid} onClose={onClose} onSubmit={submit}>
      <Field label="Name">
        <input value={name} onChange={(event) => setName(event.target.value)} />
      </Field>
      <Field label="Folder" hint="Its path on the server">
        <input required autoCapitalize="none" spellCheck={false} placeholder="/data/photos" value={baseDirectory} onChange={(event) => setBaseDirectory(event.target.value)} />
      </Field>
      {!store && (
        <Field label="Owner" hint={owners.length === 0 ? "Add an owner first." : undefined}>
          <select value={ownerId} onChange={(event) => setOwnerId(event.target.value)}>
            <option value="">Choose the owner</option>
            {owners.map((owner) => (
              <option key={owner.id} value={owner.id}>
                {personName(owner)}
              </option>
            ))}
          </select>
        </Field>
      )}
      <Field label="Only the files matching" hint="A regular expression, every photo when empty">
        <input autoCapitalize="none" spellCheck={false} value={includeMask} onChange={(event) => setIncludeMask(event.target.value)} />
      </Field>
      <Field label="Ignore the files matching" hint="A regular expression">
        <input autoCapitalize="none" spellCheck={false} value={ignoreMask} onChange={(event) => setIgnoreMask(event.target.value)} />
      </Field>
      {store && <small className="muted path">{store.id}</small>}
    </EditorSheet>
  );
}

function Owners() {
  const { data: owners } = useOwners();
  const [edited, setEdited] = useState<Owner | "new" | null>(null);
  return (
    <Section title="Owners" about="Who the stores belong to." action={<IconButton icon="add" label="Add an owner" onClick={() => setEdited("new")} />}>
      <ul className="rows">
        {owners?.map((owner) => (
          <li key={owner.id}>
            <button type="button" onClick={() => setEdited(owner)}>
              <span className="avatar" style={{ width: 44, height: 44 }}>
                <OriginalImage originalId={owner.originalId} size={44} icon="user" />
              </span>
              <span>
                {personName(owner)}
                {owner.birthDate && <small>{calendarDay(owner.birthDate)}</small>}
              </span>
              <Icon name="edit" size={18} />
            </button>
          </li>
        ))}
        {owners?.length === 0 && <li className="muted">No owner yet. A store needs one.</li>}
      </ul>
      {edited && <OwnerEditor owner={edited === "new" ? undefined : edited} onClose={() => setEdited(null)} />}
    </Section>
  );
}

function OwnerEditor({ owner, onClose }: { owner?: Owner; onClose: () => void }) {
  const api = useApi();
  const qc = useQueryClient();
  const [firstName, setFirstName] = useState(owner?.firstName ?? "");
  const [lastName, setLastName] = useState(owner?.lastName ?? "");
  const [birthDate, setBirthDate] = useState(owner?.birthDate?.slice(0, 10) ?? "");
  const valid = firstName.trim() !== "" && lastName.trim() !== "";

  async function submit() {
    if (!valid) return;
    const body = { firstName: firstName.trim(), lastName: lastName.trim(), birthDate: isoDay(birthDate) };
    if (!(await attempt(async () => void (owner ? await api.updateOwner(owner.id, body) : await api.createOwner(body)), "The owner was not saved", owner ? "Owner saved" : "Owner added"))) return;
    void qc.invalidateQueries({ queryKey: ["owners"] });
    onClose();
  }

  return (
    <EditorSheet title={owner ? "Edit owner" : "Add an owner"} action={owner ? "Save" : "Add"} valid={valid} onClose={onClose} onSubmit={submit}>
      <Field label="First name">
        <input required autoComplete="off" value={firstName} onChange={(event) => setFirstName(event.target.value)} />
      </Field>
      <Field label="Last name">
        <input required autoComplete="off" value={lastName} onChange={(event) => setLastName(event.target.value)} />
      </Field>
      <Field label="Birth date">
        <input type="date" value={birthDate} onChange={(event) => setBirthDate(event.target.value)} />
      </Field>
      {owner && <small className="muted path">{owner.id}</small>}
    </EditorSheet>
  );
}

function EditorSheet({ title, action, valid, onClose, onSubmit, children }: { title: string; action: string; valid: boolean; onClose: () => void; onSubmit: () => Promise<void>; children: ReactNode }) {
  const [busy, setBusy] = useState(false);
  const submit = async () => {
    if (busy || !valid) return;
    setBusy(true);
    await onSubmit();
    setBusy(false);
  };
  return (
    <Sheet
      title={title}
      size="small"
      onClose={onClose}
      onSubmit={() => void submit()}
      footer={
        <>
          <button type="button" className="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={!valid || busy}>
            {action}
          </button>
        </>
      }
    >
      {children}
    </Sheet>
  );
}

// -- modifications and this device ------------------------------------------------------------------------------------------

function Modifications() {
  const status = useWriteLock();
  const lockAgain = useLockAgain();
  const [changing, setChanging] = useState(false);
  if (!status?.enabled) return null;
  return (
    <Section title="Modifications" about="Changing anything asks for a PIN code, once per device.">
      {status.defaultPin && <p className="notice">The PIN code is still 0000: anyone on the network can change your collection. Choose your own.</p>}
      <div className="run-line">
        <Icon name={status.unlocked ? "unlock" : "lock"} size={20} />
        <span>{status.unlocked ? `Allowed on this device until ${until(status.expiresAt)}` : "Locked on this device"}</span>
      </div>
      <div className="button-row">
        <button type="button" className="button" onClick={status.unlocked ? lockAgain : askPin}>
          {status.unlocked ? "Lock now" : "Unlock"}
        </button>
        <button type="button" className="button" onClick={() => setChanging(true)}>
          Change the PIN code
        </button>
      </div>
      {changing && <PinEditor onClose={() => setChanging(false)} />}
    </Section>
  );
}

function PinEditor({ onClose }: { onClose: () => void }) {
  const api = useApi();
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [again, setAgain] = useState("");
  const [error, setError] = useState<string>();
  const differ = again !== "" && next !== again;
  const valid = current !== "" && next.length >= 4 && next.length <= 32 && next === again;

  async function submit() {
    setError(undefined);
    try {
      await api.changeWritePin(current, next);
      toast("PIN code changed");
      writeLockChanged();
      onClose();
    } catch (reason) {
      if (reason instanceof WritesLockedError) return;
      setError(reason instanceof UnlockRefusedError ? reason.message : "The server did not answer, try again.");
    }
  }

  const input = (value: string, onChange: (value: string) => void, autoComplete: string) => <input type="password" autoComplete={autoComplete} value={value} onChange={(event) => onChange(event.target.value)} />;
  return (
    <EditorSheet title="Change the PIN code" action="Change" valid={valid} onClose={onClose} onSubmit={submit}>
      <p>Every other device is locked again.</p>
      <Field label="Current PIN code" error={error}>
        {input(current, setCurrent, "current-password")}
      </Field>
      <Field label="New PIN code" hint="4 to 32 characters">
        {input(next, setNext, "new-password")}
      </Field>
      <Field label="New PIN code, again" error={differ ? "The two new PIN codes differ." : undefined}>
        {input(again, setAgain, "new-password")}
      </Field>
    </EditorSheet>
  );
}

const shortcuts: [keys: string, what: string][] = [
  ["Alt + Page Up, Page Down", "Go through the sections"],
  ["+ and −", "Change the size of the tiles, zoom a photo"],
  ["Left, Right", "Previous and next photo"],
  ["Home, End", "First and last photo"],
  ["Space", "Slideshow"],
  ["S, E, P", "Star, edit, add to a portfolio"],
  ["R, Shift + R", "Turn right, turn left"],
  ["I, F", "Details, full screen"],
  ["Shift + click", "Select up to there"],
  ["Ctrl + Enter", "Save a form"],
  ["Esc", "Close, or stop selecting"],
];

function ThisDevice() {
  const { authEnabled, username, logout } = useSession();
  return (
    <Section title="sotohp">
      {authEnabled && (
        <div className="run-line">
          <Icon name="user" size={20} />
          <span>{username ? `Signed in as ${username}` : "Signed in"}</span>
          <button type="button" className="button small" onClick={logout}>
            Sign out
          </button>
        </div>
      )}
      <details className="shortcuts fine-only">
        <summary>Keyboard shortcuts</summary>
        <dl>
          {shortcuts.map(([keys, what]) => (
            <div key={keys}>
              <dt>{keys}</dt>
              <dd>{what}</dd>
            </div>
          ))}
        </dl>
      </details>
      <a className="button" href="/old/">
        <Icon name="computer" size={18} /> Open the classic interface
      </a>
    </Section>
  );
}
