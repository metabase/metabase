// PROTOTYPE: the "Roman's version" switch in the jump bar. Demo pages read it to pick their styling.
import { useCallback, useSyncExternalStore } from "react";

const STORAGE_KEY = "prototype-romans-version";
const ENABLED_VALUE = "true";

const listeners = new Set<() => void>();

function subscribe(listener: () => void) {
  listeners.add(listener);
  // other tabs
  window.addEventListener("storage", listener);
  return () => {
    listeners.delete(listener);
    window.removeEventListener("storage", listener);
  };
}

function getSnapshot() {
  return localStorage.getItem(STORAGE_KEY) === ENABLED_VALUE;
}

function setIsRomansVersion(isEnabled: boolean) {
  if (isEnabled) {
    localStorage.setItem(STORAGE_KEY, ENABLED_VALUE);
  } else {
    localStorage.removeItem(STORAGE_KEY);
  }
  listeners.forEach((listener) => listener());
}

/**
 * Whether the "Roman's version" switch in the prototype jump bar is on, and a setter for it.
 * The value is shared by every component that calls the hook and survives a reload.
 */
export function useRomansVersion() {
  const isRomansVersion = useSyncExternalStore(subscribe, getSnapshot);
  const toggle = useCallback(
    (isEnabled: boolean) => setIsRomansVersion(isEnabled),
    [],
  );
  return [isRomansVersion, toggle] as const;
}
