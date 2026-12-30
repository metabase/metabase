import { type MouseEvent, useEffect, useRef } from "react";

const DOUBLE_CLICK_MS = 200;

/**
 * Returns a click handler that calls `onClick` only for a click that can't become a
 * double-click, after a short delay. A keyboard click (`detail` 0) calls it at once.
 *
 * Clicks that bubble in from portals are ignored. A click on a button or an input inside
 * the element, `onClick` going away, or an unmount cancels a pending call. Without
 * `onClick`, there is no handler.
 */
export function useClickOrDoubleClick(onClick: (() => void) | undefined) {
  const clickTimerRef = useRef<number | undefined>(undefined);
  const canClick = onClick !== undefined;

  useEffect(() => () => window.clearTimeout(clickTimerRef.current), []);
  useEffect(() => {
    if (!canClick) {
      window.clearTimeout(clickTimerRef.current);
    }
  }, [canClick]);

  if (onClick === undefined) {
    return undefined;
  }

  return (event: MouseEvent<HTMLElement>) => {
    const { target, currentTarget } = event;
    const isOnElement =
      target instanceof Element && currentTarget.contains(target);
    if (!isOnElement) {
      return;
    }

    window.clearTimeout(clickTimerRef.current);
    const control = target.closest("button, input");
    if (control !== null && currentTarget.contains(control)) {
      return;
    }

    if (event.detail === 0) {
      onClick();
    } else if (event.detail === 1) {
      clickTimerRef.current = window.setTimeout(onClick, DOUBLE_CLICK_MS);
    }
  };
}
