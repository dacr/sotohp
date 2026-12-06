"use client";

// Shared modal scaffold (overlay + header + content + footer), replacing the repeated
// `open*Modal` boilerplate every create/edit form used in the previous app (lib/modal.js's
// `openModal`). Only one modal is ever open at a time in practice — each page keeps a single
// `modal` piece of state (e.g. `{ mode: "create" } | { mode: "edit"; item } | null`) and renders
// at most one <Modal>, so no extra "single instance" guard is needed here (React already only
// mounts what a page renders).
import { useEffect, useRef, useState, type ReactNode } from "react";

export interface ModalProps {
  title: string;
  children: ReactNode;
  onClose: () => void;
  onSave?: () => Promise<boolean | void> | boolean | void; // return false to keep the modal open (validation failure)
  saveLabel?: string;
  saveDisabled?: boolean;
  cancelLabel?: string | null; // null hides the Cancel button
  hideSave?: boolean;
  headerExtra?: ReactNode; // extra action buttons in the header, before the close button
  footerExtra?: ReactNode; // extra footer buttons (e.g. a destructive "Remove"), before Cancel/Save
  widthCss?: string;
  // above any other open modal (the PIN code dialog, opened by a save from another modal) : drawn over it, and given
  // Escape / Ctrl+Enter first, so that they do not also close or save the modal underneath
  onTop?: boolean;
}

export function Modal({
  title,
  children,
  onClose,
  onSave,
  saveLabel = "Save",
  saveDisabled = false,
  cancelLabel = "Cancel",
  hideSave = false,
  headerExtra,
  footerExtra,
  widthCss,
  onTop = false,
}: ModalProps) {
  const modalRef = useRef<HTMLDivElement>(null);
  const [saving, setSaving] = useState(false);

  async function handleSave() {
    if (!onSave || saving) return;
    setSaving(true);
    try {
      const result = await onSave();
      if (result !== false) onClose();
    } finally {
      setSaving(false);
    }
  }

  // The keydown listener below is registered once, so calling handleSave/onClose from it directly
  // would forever run the closures from the first render — with whatever state the modal opened
  // with. Ctrl+Enter on FaceEditModal's combobox would then always see an empty person field and
  // warn "Please select a person", however much you had since typed or picked. Route both through
  // refs kept pointing at the current render instead.
  const handleSaveRef = useRef(handleSave);
  handleSaveRef.current = handleSave;
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  useEffect(() => {
    function onKey(e: KeyboardEvent) {
      const close = e.key === "Escape";
      const save = (e.ctrlKey || e.metaKey) && e.key === "Enter";
      // a modal on top listens before the others (capture phase) and keeps these keys to itself
      if (onTop && (close || save)) e.stopImmediatePropagation();
      if (close) onCloseRef.current();
      else if (save) handleSaveRef.current();
    }
    document.addEventListener("keydown", onKey, onTop);
    // Give the dialog itself focus only when nothing inside it already took it: React applies a
    // child's autoFocus during the layout phase, i.e. before this passive effect runs, so focusing
    // unconditionally here would pull focus straight back out of the field a modal asked to start
    // in (FaceEditModal's person combobox, for one).
    const active = document.activeElement;
    if (!(active instanceof HTMLElement) || !modalRef.current?.contains(active)) {
      modalRef.current?.focus({ preventScroll: true });
    }
    return () => document.removeEventListener("keydown", onKey, onTop);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <div
      className={onTop ? "modal-overlay on-top" : "modal-overlay"}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div className="modal" role="dialog" aria-modal="true" tabIndex={-1} ref={modalRef} style={widthCss ? { width: widthCss } : undefined}>
        <header>
          <div>{title}</div>
          <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
            {headerExtra}
            <button type="button" className="close" title="Close" onClick={onClose}>
              ✕
            </button>
          </div>
        </header>
        <div className="content">{children}</div>
        <footer>
          {footerExtra}
          {cancelLabel !== null && (
            <button type="button" className="cancel" onClick={onClose}>
              {cancelLabel}
            </button>
          )}
          {!hideSave && onSave && (
            <button type="button" className="save" disabled={saving || saveDisabled} onClick={handleSave}>
              {saveLabel}
            </button>
          )}
        </footer>
      </div>
    </div>
  );
}
