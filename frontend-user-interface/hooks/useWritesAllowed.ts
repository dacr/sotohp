"use client";

import { useSyncExternalStore } from "react";
import { getWritesAllowed, onWritesAllowedChanged } from "../lib/write-lock";

/** True while the write operations are allowed (write lock disabled or unlocked), to show the actions needing them. */
export function useWritesAllowed(): boolean {
  return useSyncExternalStore(onWritesAllowedChanged, getWritesAllowed, () => false);
}
