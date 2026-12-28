// The PIN code of the modifications : asked from the lock button, or by itself when a change is refused, which is then
// made once unlocked (see lib/write-lock.ts).
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { UnlockRefusedError, type WriteLock } from "../lib/api-client";
import { useApi } from "../lib/session";
import { getWritesAllowed, onWriteLockChanged, onWritesAllowedChanged, setUnlockAsker, setWritesAllowed } from "../lib/write-lock";
import { attempt, Sheet, toast } from "./kit";

export function useWriteLock() {
  const api = useApi();
  return useQuery({ queryKey: ["lock"], queryFn: () => api.writeLockStatus(), staleTime: 60_000 }).data;
}

/** Whether a change would be accepted right now, for the actions that make no sense otherwise. */
export function useWritesAllowed(): boolean {
  return useSyncExternalStore(onWritesAllowedChanged, getWritesAllowed);
}

export function until(iso: string | undefined): string {
  return iso ? new Date(iso).toLocaleString(undefined, { weekday: "long", hour: "2-digit", minute: "2-digit" }) : "";
}

let openDialog: () => void = () => {};
/** Opens the PIN code dialog. */
export const askPin = () => openDialog();

export function useLockAgain() {
  const api = useApi();
  const qc = useQueryClient();
  return () => attempt(async () => qc.setQueryData(["lock"], await api.lockWrites()), "Could not lock the modifications", "Modifications locked");
}

export function UnlockDialog() {
  const api = useApi();
  const qc = useQueryClient();
  const status = useWriteLock();
  const [asking, setAsking] = useState(false);
  const [pin, setPin] = useState("");
  const [letters, setLetters] = useState(false);
  const [error, setError] = useState<string>();
  const [busy, setBusy] = useState(false);
  const settle = useRef<((unlocked: boolean) => void) | null>(null);

  useEffect(() => {
    setWritesAllowed(!!status && (!status.enabled || status.unlocked));
  }, [status]);

  useEffect(() => {
    const open = () => {
      setPin("");
      setError(undefined);
      setAsking(true);
    };
    openDialog = open;
    setUnlockAsker(
      () =>
        new Promise<boolean>((resolve) => {
          settle.current = resolve;
          open();
        })
    );
    const stop = onWriteLockChanged(() => void qc.invalidateQueries({ queryKey: ["lock"] }));
    return () => {
      stop();
      setUnlockAsker(null);
    };
  }, [qc]);

  // the unlock ends by itself : shown locked again at that time
  useEffect(() => {
    if (!status?.unlocked || !status.expiresAt) return;
    const delay = new Date(status.expiresAt).getTime() - Date.now() + 1000;
    const timer = setTimeout(() => void qc.invalidateQueries({ queryKey: ["lock"] }), Math.max(0, Math.min(delay, 2 ** 31 - 1)));
    return () => clearTimeout(timer);
  }, [status, qc]);

  if (!asking) return null;

  const close = (unlocked: boolean) => {
    setAsking(false);
    settle.current?.(unlocked);
    settle.current = null;
  };

  async function unlock() {
    if (!pin.trim() || busy) return;
    setBusy(true);
    try {
      const unlocked: WriteLock = await api.unlockWrites(pin.trim());
      qc.setQueryData(["lock"], { ...unlocked, token: undefined });
      toast(`Modifications allowed until ${until(unlocked.expiresAt)}`);
      close(true);
    } catch (reason) {
      setPin("");
      setError(reason instanceof UnlockRefusedError ? reason.message : "The server did not answer, try again.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <Sheet
      title="Unlock modifications"
      size="small"
      onClose={() => close(false)}
      onSubmit={unlock}
      footer={
        <>
          <button type="button" className="button" onClick={() => close(false)}>
            Cancel
          </button>
          <button type="submit" className="button primary" disabled={busy || !pin.trim()}>
            Unlock
          </button>
        </>
      }
    >
      <p>Enter the PIN code to change things from this device.</p>
      {status?.defaultPin && <p className="notice">The PIN code is still 0000. Change it in Settings once unlocked.</p>}
      <input
        className="pin-input"
        type="password"
        inputMode={letters ? "text" : "numeric"}
        autoComplete="off"
        data-autofocus
        aria-label="PIN code"
        aria-invalid={!!error}
        value={pin}
        onChange={(event) => setPin(event.target.value)}
      />
      {error && <p className="error">{error}</p>}
      <button type="button" className="text-button touch-only" onClick={() => setLetters(!letters)}>
        {letters ? "Digits keyboard" : "My PIN code has letters"}
      </button>
    </Sheet>
  );
}
