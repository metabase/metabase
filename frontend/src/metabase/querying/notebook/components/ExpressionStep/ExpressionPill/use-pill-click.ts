import { type MouseEvent, useEffect, useRef } from "react";

const DOUBLE_CLICK_MS = 200;

/**
 * A mouse click opens only after it can't become a double-click. A keyboard click
 * opens at once. Clicks on a button or an input inside the pill don't open it.
 */
export function usePillClick(onOpen: (() => void) | undefined) {
  const clickTimerRef = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(clickTimerRef.current), []);

  return (event: MouseEvent<HTMLElement>) => {
    const { target, currentTarget } = event;
    const control =
      target instanceof Element ? target.closest("button, input") : null;
    const isOnControl = control !== null && currentTarget.contains(control);
    if (onOpen === undefined || isOnControl) {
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
