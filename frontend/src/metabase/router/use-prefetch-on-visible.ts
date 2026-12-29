import { useCallback, useRef } from "react";

import { observeLinkForPrefetch } from "./prefetch";

/**
 * Watch a link so its target starts loading when it comes into view.
 *
 * Returns a ref callback. Pass `null` for a link with no target, or one that
 * should not be watched.
 *
 * react-router's `Link` passes a new ref on every render, so this runs on each
 * one and must not set state, or every link render would schedule another.
 */
export function usePrefetchOnVisible(path: string | null) {
  const stopObservingRef = useRef<(() => void) | null>(null);

  return useCallback(
    (element: HTMLElement | null) => {
      stopObservingRef.current?.();
      stopObservingRef.current =
        element != null && path != null
          ? observeLinkForPrefetch(element, path)
          : null;
    },
    [path],
  );
}
