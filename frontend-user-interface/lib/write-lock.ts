// The write lock (backend: security/WriteLockService) : on top of the authentication, every write operation of the
// API (POST, PUT, DELETE) needs this browser to be unlocked with a PIN code first, for a fixed time. The backend keeps
// the unlock in an HttpOnly cookie, sent by the browser with every request.
//
// A write refused because of the lock (423 Locked) asks for the PIN code through the dialog of <WriteLockControl>,
// registered here, then the API client retries it once : the user never has to redo what they were doing. Writes
// refused at the same time share a single dialog.

/** Thrown by the API client when a write stays refused : no PIN code given. */
export class WritesLockedError extends Error {
  constructor() {
    super("Write operations are locked");
    this.name = "WritesLockedError";
  }
}

type UnlockAsker = () => Promise<boolean>;

let asker: UnlockAsker | null = null;
let pending: Promise<boolean> | null = null;

/** Registered by <WriteLockControl> : opens the PIN code dialog, true once unlocked, false when cancelled. */
export function setUnlockAsker(next: UnlockAsker | null) {
  asker = next;
}

export function askUnlock(): Promise<boolean> {
  if (!asker) return Promise.resolve(false);
  if (!pending) pending = asker().finally(() => (pending = null));
  return pending;
}

// the PIN code changed from the settings : the header shows the new state of the lock
const changeListeners = new Set<() => void>();

export function onWriteLockChanged(listener: () => void): () => void {
  changeListeners.add(listener);
  return () => changeListeners.delete(listener);
}

export function writeLockChanged() {
  changeListeners.forEach((listener) => listener());
}
