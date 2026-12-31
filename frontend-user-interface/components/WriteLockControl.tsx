"use client";

// The lock button of the header and the PIN code dialog of the write lock (see lib/write-lock.ts) : 🔒 while the
// writes are refused, 🔓 while they are accepted, until the time the unlock ends. The dialog opens from the button,
// or by itself when a write is refused, which is then made again once unlocked.
import { useCallback, useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { BASE_PATH } from "../lib/base-path";
import { UnlockRefusedError, type WriteLock } from "../lib/api-client";
import { useAuth } from "../lib/keycloak-auth";
import { showError, showSuccess } from "../lib/toast";
import { onWriteLockChanged, setUnlockAsker, setWritesAllowed } from "../lib/write-lock";
import { Modal } from "./Modal";

function timeOf(iso: string | undefined): string {
  return iso ? new Date(iso).toLocaleString(undefined, { weekday: "short", hour: "2-digit", minute: "2-digit" }) : "";
}

export function WriteLockControl() {
  const { api } = useAuth();
  const [status, setStatus] = useState<WriteLock | null>(null);
  const [asking, setAsking] = useState(false);
  const [pin, setPin] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // how the dialog ends, for a write waiting for it
  const settle = useRef<((unlocked: boolean) => void) | null>(null);

  const refresh = useCallback(() => {
    api
      .writeLockStatus()
      .then(setStatus)
      .catch(() => setStatus(null));
  }, [api]);

  useEffect(refresh, [refresh]);
  // shared with the actions shown only while the writes are allowed
  useEffect(() => setWritesAllowed(!!status && (!status.enabled || status.unlocked)), [status]);
  // the PIN code changed from the settings
  useEffect(() => onWriteLockChanged(refresh), [refresh]);

  // the unlock ends by itself : shown locked again at that time
  useEffect(() => {
    if (!status?.unlocked || !status.expiresAt) return;
    const delay = new Date(status.expiresAt).getTime() - Date.now();
    const timer = setTimeout(refresh, Math.max(0, Math.min(delay + 1000, 2 ** 31 - 1)));
    return () => clearTimeout(timer);
  }, [status, refresh]);

  const open = useCallback(() => {
    setPin("");
    setError(null);
    setAsking(true);
  }, []);

  const close = useCallback((unlocked: boolean) => {
    setAsking(false);
    settle.current?.(unlocked);
    settle.current = null;
  }, []);

  // a refused write asks for the PIN code through this dialog
  useEffect(() => {
    setUnlockAsker(
      () =>
        new Promise<boolean>((resolve) => {
          settle.current = resolve;
          open();
        })
    );
    return () => setUnlockAsker(null);
  }, [open]);

  async function unlock(): Promise<boolean> {
    if (!pin.trim() || busy) return false;
    setBusy(true);
    try {
      const unlocked = await api.unlockWrites(pin.trim());
      setStatus({ ...unlocked, token: undefined });
      showSuccess(`Modifications allowed until ${timeOf(unlocked.expiresAt)}`);
      close(true);
      return true;
    } catch (e) {
      setPin("");
      setError(e instanceof UnlockRefusedError ? e.message : "Could not unlock");
      return false;
    } finally {
      setBusy(false);
    }
  }

  async function lock() {
    try {
      setStatus(await api.lockWrites());
      showSuccess("Modifications locked");
    } catch {
      showError("Could not lock the modifications");
    }
  }

  if (!status?.enabled) return null;

  return (
    <>
      {status.unlocked ? (
        <button
          type="button"
          className={status.defaultPin ? "write-lock unlocked default-pin" : "write-lock unlocked"}
          onClick={lock}
          title={`Modifications allowed until ${timeOf(status.expiresAt)} - click to lock them${status.defaultPin ? " (the PIN code is still 0000 : change it in Settings)" : ""}`}
        >
          🔓
        </button>
      ) : (
        <button type="button" className="write-lock" onClick={open} title="Modifications locked - click to unlock them with the PIN code">
          🔒
        </button>
      )}
      {asking &&
        // at the end of the page and above the other modals : the save of an open modal is what asks for it
        createPortal(
        <Modal title="Unlock the modifications" onClose={() => close(false)} onSave={unlock} saveLabel="Unlock" saveDisabled={busy || !pin.trim()} widthCss="320px" onTop>
          <form
            onSubmit={(e) => {
              e.preventDefault();
              unlock();
            }}
          >
            <p style={{ marginTop: 0 }}>Enter the PIN code to allow modifications from this browser.</p>
            {status.defaultPin && (
              <p style={{ color: "#92400e" }}>
                The PIN code is still <code>0000</code> : change it in <a href={`${BASE_PATH}/settings/#pin`}>Settings</a> once unlocked.
              </p>
            )}
            <input
              type="password"
              inputMode="numeric"
              autoComplete="off"
              autoFocus
              value={pin}
              onChange={(e) => setPin(e.target.value)}
              aria-label="PIN code"
              style={{ width: "100%", fontSize: "1.4rem", letterSpacing: "0.3em", textAlign: "center" }}
            />
            {error && <p style={{ color: "#dc2626", marginBottom: 0 }}>{error}</p>}
          </form>
        </Modal>,
          document.body
        )}
    </>
  );
}
