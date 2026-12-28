// The pieces every screen is made of : buttons, sheets, menus, toasts, confirmations.
import { useEffect, useRef, useState, useSyncExternalStore, type ButtonHTMLAttributes, type PointerEvent, type ReactNode } from "react";
import { HttpError, isRefused } from "../lib/api-client";
import { useBackToClose } from "../lib/router";
import { WritesLockedError } from "../lib/write-lock";
import { Icon, type IconName } from "./icons";

export function IconButton({ icon, label, filled, size, className, ...rest }: { icon: IconName; label: string; filled?: boolean; size?: number } & ButtonHTMLAttributes<HTMLButtonElement>) {
  return (
    <button type="button" className={`icon-button ${className ?? ""}`} aria-label={label} title={label} {...rest}>
      <Icon name={icon} filled={filled} size={size} />
    </button>
  );
}

export function Spinner({ label = "Loading" }: { label?: string }) {
  return (
    <div className="spinner" role="status">
      <span />
      <p>{label}</p>
    </div>
  );
}

/** What a screen says when it has nothing to show : why, and what to do about it. */
export function Empty({ icon, title, children }: { icon: IconName; title: string; children?: ReactNode }) {
  return (
    <div className="empty">
      <Icon name={icon} size={40} />
      <h2>{title}</h2>
      {children}
    </div>
  );
}

function reasonOf(error: unknown): string {
  // nobody answered, or the web server in front of sotohp did in its place
  if (!(error instanceof HttpError) || [502, 503, 504].includes(error.status)) return "The server cannot be reached. Check your connection, then try again.";
  if (error.status === 404) return "It is no longer there.";
  if (isRefused(error)) return "You are not allowed to see this.";
  return "The server did not answer as expected.";
}

export function LoadError({ what, error, retry }: { what: string; error: unknown; retry: () => void }) {
  return (
    <Empty icon="bug" title={`Could not load ${what}`}>
      <p>{reasonOf(error)}</p>
      <button className="button" onClick={retry}>
        Try again
      </button>
    </Empty>
  );
}

// -- sheet : slides up from the bottom of a phone, a dialog in the middle of a larger screen -------------------------

interface SheetProps {
  title: string;
  onClose: () => void;
  children: ReactNode;
  /** the buttons kept in sight at the bottom */
  footer?: ReactNode;
  size?: "small" | "medium" | "large";
  /** Ctrl+Enter, or Enter in a one line field of a form */
  onSubmit?: () => void;
  /** asked before losing what was typed */
  dirty?: boolean;
}

export function Sheet({ title, onClose, children, footer, size = "medium", onSubmit, dirty }: SheetProps) {
  const dialog = useRef<HTMLDialogElement>(null);
  const drag = useRef<{ y: number; time: number } | null>(null);
  // the back button was already taken by the browser : the sheet takes a new history entry when the user stays
  const [stays, setStays] = useState(0);

  async function requestClose() {
    if (dirty && !(await confirmChoice({ title: "Discard your changes?", action: "Discard", danger: true }))) setStays((n) => n + 1);
    else onClose();
  }

  useEffect(() => {
    const element = dialog.current!;
    const focused = document.activeElement as HTMLElement | null;
    element.showModal();
    // the browser would take the first button, the one that closes ; React's autoFocus comes before the dialog is shown
    (element.querySelector<HTMLElement>("[data-autofocus]") ?? element).focus();
    return () => {
      element.close();
      focused?.focus?.({ preventScroll: true });
    };
  }, []);

  const onDown = (event: PointerEvent<HTMLElement>) => {
    if (event.pointerType === "mouse" || (event.target as HTMLElement).closest("button")) return;
    drag.current = { y: event.clientY, time: event.timeStamp };
    event.currentTarget.setPointerCapture(event.pointerId);
  };
  const onMove = (event: PointerEvent<HTMLElement>) => {
    if (!drag.current) return;
    dialog.current!.style.translate = `0 ${Math.max(0, event.clientY - drag.current.y)}px`;
    dialog.current!.style.transition = "none";
  };
  const onUp = (event: PointerEvent<HTMLElement>) => {
    if (!drag.current) return;
    const distance = event.clientY - drag.current.y;
    const speed = distance / Math.max(1, event.timeStamp - drag.current.time);
    drag.current = null;
    dialog.current!.style.transition = "";
    dialog.current!.style.translate = "";
    if (distance > 120 || (distance > 30 && speed > 0.5)) requestClose();
  };

  return (
    <dialog
      ref={dialog}
      className={`sheet sheet-${size}`}
      tabIndex={-1}
      aria-label={title}
      onCancel={(event) => {
        event.preventDefault();
        requestClose();
      }}
      onPointerDown={(event) => event.target === dialog.current && requestClose()}
      onKeyDown={(event) => {
        event.stopPropagation(); // the shortcuts of the screen behind
        if (event.key === "Enter" && (event.ctrlKey || event.metaKey) && onSubmit) {
          event.preventDefault();
          onSubmit();
        }
      }}
    >
      <BackGuard key={stays} onClose={requestClose} />
      <form
        className="sheet-body"
        onSubmit={(event) => {
          event.preventDefault();
          onSubmit?.();
        }}
      >
        <header onPointerDown={onDown} onPointerMove={onMove} onPointerUp={onUp} onPointerCancel={onUp}>
          <span className="sheet-handle" />
          <h2>{title}</h2>
          <IconButton icon="close" label="Close" onClick={requestClose} />
        </header>
        <div className="sheet-content">{children}</div>
        {footer && <footer>{footer}</footer>}
      </form>
    </dialog>
  );
}

function BackGuard({ onClose }: { onClose: () => void }) {
  useBackToClose(true, onClose);
  return null;
}

export interface MenuItem {
  icon: IconName;
  label: string;
  hint?: string;
  danger?: boolean;
  filled?: boolean;
  disabled?: boolean;
  onSelect: () => void;
}

/** A list of actions ; the action runs once the menu is closed. */
export function MenuSheet({ title, items, onClose }: { title: string; items: (MenuItem | false | null | undefined)[]; onClose: () => void }) {
  return (
    <Sheet title={title} size="small" onClose={onClose}>
      <ul className="menu">
        {items.map(
          (item) =>
            item && (
              <li key={item.label}>
                <button
                  type="button"
                  className={item.danger ? "danger" : undefined}
                  disabled={item.disabled}
                  onClick={() => {
                    onClose();
                    item.onSelect();
                  }}
                >
                  <Icon name={item.icon} filled={item.filled} />
                  <span>{item.label}</span>
                  {item.hint && <small>{item.hint}</small>}
                </button>
              </li>
            )
        )}
      </ul>
    </Sheet>
  );
}

// -- small stores for what any code may ask to show -------------------------------------------------------------------

function createStore<T>(initial: T) {
  let value = initial;
  const listeners = new Set<() => void>();
  return {
    get: () => value,
    set: (next: T) => {
      value = next;
      listeners.forEach((listener) => listener());
    },
    use: () =>
      useSyncExternalStore(
        (listener) => {
          listeners.add(listener);
          return () => listeners.delete(listener);
        },
        () => value
      ),
  };
}

interface Toast {
  id: number;
  message: string;
  bad?: boolean;
  action?: { label: string; run: () => void };
}
const toastStore = createStore<Toast | null>(null);
let toastId = 0;

export function toast(message: string, options: Omit<Toast, "id" | "message"> = {}) {
  toastStore.set({ id: ++toastId, message, ...options });
}

/** Tells that something failed. A cancelled PIN code dialog is a choice, not a failure. */
export function reportFailure(error: unknown, message: string) {
  if (error instanceof WritesLockedError) toast("Nothing changed: modifications are locked.");
  else {
    console.error(message, error);
    toast(message, { bad: true });
  }
}

/** Runs a change, tells how it went, true when it succeeded. */
export async function attempt(change: () => Promise<unknown>, failure: string, success?: string): Promise<boolean> {
  try {
    await change();
    if (success) toast(success);
    return true;
  } catch (error) {
    reportFailure(error, failure);
    return false;
  }
}

export function ToastHost() {
  const current = toastStore.use();
  const host = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!current) return;
    // shown again at each message : above the dialogs opened since the last one
    host.current?.hidePopover?.();
    host.current?.showPopover?.();
    const timer = setTimeout(() => toastStore.set(null), current.bad || current.action ? 6000 : 3200);
    return () => clearTimeout(timer);
  }, [current]);
  return (
    <div ref={host} popover="manual" className={`toast ${current ? "shown" : ""} ${current?.bad ? "bad" : ""}`} role="status">
      <span>{current?.message}</span>
      {current?.action && (
        <button
          onClick={() => {
            current.action!.run();
            toastStore.set(null);
          }}
        >
          {current.action.label}
        </button>
      )}
    </div>
  );
}

interface Confirmation {
  title: string;
  text?: string;
  action: string;
  danger?: boolean;
  resolve: (yes: boolean) => void;
}
const confirmStore = createStore<Confirmation | null>(null);

export function confirmChoice(question: Omit<Confirmation, "resolve">): Promise<boolean> {
  return new Promise((resolve) => confirmStore.set({ ...question, resolve }));
}

export function ConfirmHost() {
  const current = confirmStore.use();
  if (!current) return null;
  const answer = (yes: boolean) => {
    confirmStore.set(null);
    current.resolve(yes);
  };
  return (
    <Sheet
      title={current.title}
      size="small"
      onClose={() => answer(false)}
      onSubmit={() => answer(true)}
      footer={
        <>
          <button type="button" className="button" onClick={() => answer(false)}>
            Cancel
          </button>
          <button type="submit" className={`button ${current.danger ? "danger" : "primary"}`} data-autofocus>
            {current.action}
          </button>
        </>
      }
    >
      {current.text && <p>{current.text}</p>}
    </Sheet>
  );
}

// -- choices ----------------------------------------------------------------------------------------------------------

export function Segmented<T extends string>({ label, value, options, onChange }: { label: string; value: T; options: { value: T; label: string }[]; onChange: (value: T) => void }) {
  return (
    <div className="segmented" role="radiogroup" aria-label={label}>
      {options.map((option) => (
        <button key={option.value} type="button" role="radio" aria-checked={option.value === value} onClick={() => onChange(option.value)}>
          {option.label}
        </button>
      ))}
    </div>
  );
}

export function Toggle({ label, checked, onChange }: { label: string; checked: boolean; onChange: (checked: boolean) => void }) {
  return (
    <label className="toggle">
      <input type="checkbox" role="switch" checked={checked} onChange={(event) => onChange(event.target.checked)} />
      <span>{label}</span>
    </label>
  );
}

export function FilterField({ value, onChange, placeholder }: { value: string; onChange: (value: string) => void; placeholder: string }) {
  return (
    <div className="filter-field">
      <Icon name="search" size={20} />
      <input type="search" enterKeyHint="search" value={value} placeholder={placeholder} aria-label={placeholder} onChange={(event) => onChange(event.target.value)} />
      {value && <IconButton icon="close" size={18} label="Clear" onClick={() => onChange("")} />}
    </div>
  );
}

export function Field({ label, hint, error, children }: { label: string; hint?: string; error?: string; children: ReactNode }) {
  return (
    <label className="field">
      <span>{label}</span>
      {children}
      {error ? <small className="error">{error}</small> : hint && <small>{hint}</small>}
    </label>
  );
}

export async function copyText(text: string, what: string) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    // no clipboard access on a plain http address
    const area = document.createElement("textarea");
    area.value = text;
    (document.querySelector("dialog[open]") ?? document.body).append(area);
    area.select();
    document.execCommand("copy");
    area.remove();
  }
  toast(`${what} copied`);
}
