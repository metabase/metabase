import { useCallback, useSyncExternalStore } from "react";

/** Values kept for the browser session, by key, outside any component. */
export class SessionStore<T> {
  private values = new Map<string, T>();
  private listeners = new Set<() => void>();

  get = (key: string): T | undefined => this.values.get(key);

  set = (key: string, value: T) => {
    this.values.set(key, value);
    this.listeners.forEach((listener) => listener());
  };

  delete = (key: string) => {
    this.values.delete(key);
    this.listeners.forEach((listener) => listener());
  };

  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };
}

/**
 * Like `useState`, but kept in `store` under `key`, so another component
 * with the same key (another tab of the same metric) sees the same value.
 */
export function useSessionState<T>(
  store: SessionStore<T>,
  key: string,
  initial: T,
): [T, (value: T) => void] {
  const stored = useSyncExternalStore(store.subscribe, () => store.get(key));
  const setValue = useCallback(
    (value: T) => store.set(key, value),
    [store, key],
  );
  return [stored ?? initial, setValue];
}
