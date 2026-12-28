// Small remembered choices (localStorage) : private browsing or a full storage must never break the page.
import { useCallback, useEffect, useState } from "react";

export function readPref<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key);
    return raw === null ? fallback : (JSON.parse(raw) as T);
  } catch {
    return fallback;
  }
}

export function writePref(key: string, value: unknown) {
  try {
    if (value === undefined || value === null) localStorage.removeItem(key);
    else localStorage.setItem(key, JSON.stringify(value));
  } catch {
    /* best-effort */
  }
}

const sharers = new Map<string, Set<(value: unknown) => void>>();

/** A useState remembered on this device, the same one wherever its key is used. */
export function usePref<T>(key: string, fallback: T): [T, (value: T) => void] {
  const [value, setValue] = useState<T>(() => readPref(key, fallback));
  useEffect(() => {
    const listener = (next: unknown) => setValue(next as T);
    const listeners = sharers.get(key) ?? new Set();
    sharers.set(key, listeners.add(listener));
    return () => {
      listeners.delete(listener);
    };
  }, [key]);
  const update = useCallback(
    (next: T) => {
      writePref(key, next);
      sharers.get(key)?.forEach((listener) => listener(next));
    },
    [key]
  );
  return [value, update];
}

// What a screen was showing (filter, sort, scroll position...), kept while the app is open : coming back to a screen
// finds it as it was left.
const screenMemory = new Map<string, unknown>();

export function useScreenState<T>(key: string, initial: T): [T, (value: T | ((old: T) => T)) => void] {
  const [value, setValue] = useState<T>(() => (screenMemory.has(key) ? (screenMemory.get(key) as T) : initial));
  const update = useCallback(
    (next: T | ((old: T) => T)) =>
      setValue((old) => {
        const resolved = typeof next === "function" ? (next as (old: T) => T)(old) : next;
        screenMemory.set(key, resolved);
        return resolved;
      }),
    [key]
  );
  return [value, update];
}
