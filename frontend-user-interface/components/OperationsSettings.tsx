"use client";

import { useOperations } from "../hooks/useOperations";
import { useTicker } from "../hooks/useTicker";
import type { OperationRun, OperationStatus } from "../lib/api-client";
import { ago, compactDuration, secondsSince } from "../lib/sync-status";
import { showWarning } from "../lib/toast";
import { WritesLockedError } from "../lib/write-lock";

// What each operation is for, and when to run it.
const DESCRIPTIONS: Record<string, string> = {
  "face-inference": "Suggests who the unconfirmed faces are, from the faces you have already identified. Run it after naming new faces : the suggestions wait for you in the faces review.",
  "face-clustering": "Groups visually similar faces, to name a whole group of unknown faces at once. Run it after many new photos or after identifying faces.",
  "media-clustering": "Groups visually similar photos (bursts, near duplicates, same scene). Run it after adding many photos.",
};

const fmt = (n: number) => n.toLocaleString();

function Figures({ figures }: { figures?: { label: string; value: string }[] }) {
  if (!figures || figures.length === 0) return null;
  return (
    <div className="muted-sm op-figures">
      {figures.map((f) => (
        <span key={f.label}>
          {f.label} : <strong>{f.value}</strong>
        </span>
      ))}
    </div>
  );
}

function LastRunLine({ run, now }: { run: OperationRun; now: number }) {
  const took = (new Date(run.finishedAt).getTime() - new Date(run.startedAt).getTime()) / 1000;
  const title = run.outcome === "failed" ? "Failed" : run.outcome === "stopped" ? "Stopped" : "Completed";
  const tone = run.outcome === "failed" ? "bad" : run.outcome === "stopped" ? "warn" : "ok";
  return (
    <div className="op-last-run">
      <div className="sync-status-header">
        <span className={`sync-dot sync-dot--${tone}`} />
        <strong>{title}</strong>
        <span className="muted-sm" title={new Date(run.finishedAt).toLocaleString()}>
          {ago(run.finishedAt, now)} · took {compactDuration(took)}
        </span>
      </div>
      <Figures figures={run.snapshot.figures} />
      {run.failure && <div className="sync-alert sync-alert--bad">{run.failure}</div>}
    </div>
  );
}

function Operation({ op, busy, now, onStart, onStop }: { op: OperationStatus; busy: boolean; now: number; onStart: () => void; onStop: () => void }) {
  const snapshot = op.snapshot;
  const percent = snapshot && snapshot.total > 0 ? Math.min(100, (snapshot.done / snapshot.total) * 100) : null;
  const last = op.lastCompletedAt;
  return (
    <div className="op-item">
      <div className="sync-status-header">
        <span className={`sync-dot sync-dot--${op.running ? "busy" : "idle"}`} />
        <strong>{op.title}</strong>
        <span className="muted-sm" title={last ? new Date(last).toLocaleString() : undefined}>
          {last ? `last done ${new Date(last).toLocaleString()} (${ago(last, now)})` : "never done"}
        </span>
        <span className="spacer" />
        {op.running ? (
          <button className="btn btn-soft" disabled={op.stopping} onClick={onStop}>
            {op.stopping ? "Stopping…" : "■ Stop"}
          </button>
        ) : (
          <button className="btn btn-soft" disabled={busy} onClick={onStart} title={busy ? "Another operation is running, one at a time" : undefined}>
            ▷ Start
          </button>
        )}
      </div>
      <div className="muted-sm op-description">{DESCRIPTIONS[op.kind] ?? ""}</div>
      {op.running && snapshot && (
        <div className="op-running">
          <div className="muted-sm">
            {snapshot.phase}
            {op.startedAt && <> · for {compactDuration(secondsSince(op.startedAt, now))}</>}
            {percent !== null && (
              <>
                {" "}
                · {fmt(snapshot.done)} / {fmt(snapshot.total)} ({percent.toFixed(percent < 10 ? 1 : 0)}%)
              </>
            )}
          </div>
          {percent !== null && (
            <div className="sync-progress">
              <div style={{ width: `${percent}%` }} />
            </div>
          )}
          <Figures figures={snapshot.figures} />
        </div>
      )}
      {!op.running && op.lastRun && <LastRunLine run={op.lastRun} now={now} />}
    </div>
  );
}

export function OperationsSettings() {
  const { operations, unreachable, start, starting, stop } = useOperations();
  const anyRunning = !!operations?.some((op) => op.running);
  const now = useTicker(true, anyRunning ? 1000 : 30_000);

  async function handleStart(kind: string) {
    try {
      await start(kind);
    } catch (e) {
      if (e instanceof WritesLockedError) return; // PIN code dialog cancelled
      showWarning(/status: 409\b/.test(String(e)) ? "Another operation is already running." : "Couldn't start the operation.");
    }
  }

  async function handleStop(kind: string) {
    try {
      await stop(kind);
    } catch (e) {
      if (!(e instanceof WritesLockedError)) showWarning("Couldn't stop the operation.");
    }
  }

  return (
    <div className="settings-card">
      <h3>Faces and similarity</h3>
      <p className="muted">
        Heavy operations run on demand, in the background, one at a time : they read every face or photo vector. You can keep using sotohp meanwhile — a face you confirm while the inference runs
        keeps your choice.
      </p>
      {unreachable && <div className="sync-alert sync-alert--bad">The server does not answer.</div>}
      <div className="op-list">
        {(operations ?? []).map((op) => (
          <Operation key={op.kind} op={op} busy={anyRunning || starting} now={now} onStart={() => handleStart(op.kind)} onStop={() => handleStop(op.kind)} />
        ))}
      </div>
    </div>
  );
}
