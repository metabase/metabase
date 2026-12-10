import { type MouseEvent, useEffect, useRef } from "react";

/** A second click within this time makes a double-click. */
const DOUBLE_CLICK_MS = 200;

/**
 * Click handler for a pill that opens on a click and renames on a double-click.
 * The click waits until it can't become a double-click.
 */
export function usePillClick(onOpen: (() => void) | undefined) {
  const clickTimerRef = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(clickTimerRef.current), []);

  return (event: MouseEvent<HTMLElement>) => {
    const { target, currentTarget } = event;
    const control =
      target instanceof Element ? target.closest("button, input") : null;
    const isOnControl = control != null && currentTarget.contains(control);
    if (onOpen == null || isOnControl) {
      return;
    }

    window.clearTimeout(clickTimerRef.current);
    if (event.detail === 0) {
      onOpen();
    } else if (event.detail === 1) {
      clickTimerRef.current = window.setTimeout(onOpen, DOUBLE_CLICK_MS);
    }
  };
}
