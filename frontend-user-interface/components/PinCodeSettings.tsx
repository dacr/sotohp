"use client";

// The PIN code of the write lock (see lib/write-lock.ts) : 0000 at first start, changed here given the current one.
// The other browsers are locked again, this one stays unlocked.
import { useEffect, useState } from "react";
import { UnlockRefusedError } from "../lib/api-client";
import { useAuth } from "../lib/keycloak-auth";
import { showSuccess } from "../lib/toast";
import { onWriteLockChanged, writeLockChanged } from "../lib/write-lock";

export function PinCodeSettings() {
  const { api } = useAuth();
  const [enabled, setEnabled] = useState(false);
  const [defaultPin, setDefaultPin] = useState(false);
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [repeat, setRepeat] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    const refresh = () =>
      api
        .writeLockStatus()
        .then((status) => {
          setEnabled(status.enabled);
          setDefaultPin(!!status.defaultPin);
        })
        .catch(() => setEnabled(false));
    refresh();
    return onWriteLockChanged(refresh);
  }, [api]);

  async function change(e: React.FormEvent) {
    e.preventDefault();
    if (busy) return;
    if (next !== repeat) return setError("The two new PIN codes differ");
    setBusy(true);
    setError(null);
    try {
      await api.changeWritePin(current, next);
      setCurrent("");
      setNext("");
      setRepeat("");
      showSuccess("PIN code changed");
      writeLockChanged();
    } catch (err) {
      setError(err instanceof UnlockRefusedError ? err.message : "Could not change the PIN code");
    } finally {
      setBusy(false);
    }
  }

  if (!enabled) return null;

  return (
    <div className="settings-card" id="pin">
      <h3>PIN code</h3>
      <p className="muted">
        Modifications need this browser to be unlocked with the PIN code (🔒 in the header). Changing it locks every other browser again. It is kept hashed by the server, and the
        attempts are limited.
      </p>
      {defaultPin && (
        <p style={{ color: "#92400e" }}>
          The PIN code is still <code>0000</code> : change it.
        </p>
      )}
      <form className="pin-form" onSubmit={change}>
        <label>
          Current PIN code
          <input type="password" inputMode="numeric" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} />
        </label>
        <label>
          New PIN code
          <input type="password" inputMode="numeric" autoComplete="new-password" value={next} onChange={(e) => setNext(e.target.value)} />
        </label>
        <label>
          New PIN code, again
          <input type="password" inputMode="numeric" autoComplete="new-password" value={repeat} onChange={(e) => setRepeat(e.target.value)} />
        </label>
        <button type="submit" className="primary" disabled={busy || !current || !next || !repeat}>
          Change the PIN code
        </button>
      </form>
      <p className="muted-sm">4 to 32 characters.</p>
      {error && <p style={{ color: "#dc2626" }}>{error}</p>}
    </div>
  );
}
