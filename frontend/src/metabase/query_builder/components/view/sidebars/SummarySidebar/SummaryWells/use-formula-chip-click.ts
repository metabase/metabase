import { type MouseEvent, useEffect, useRef } from "react";

// A second click within this time makes a double-click.
const DOUBLE_CLICK_MS = 200;

/**
 * Click handler for a formula chip.
 * Single-click opens the formula bar; double-click renames the chip.
 */
export function useFormulaChipClick(onEditFormula: (() => void) | undefined) {
  const clickTimer = useRef<number | undefined>(undefined);
  useEffect(() => () => window.clearTimeout(clickTimer.current), []);

  const handleClick = (event: MouseEvent<HTMLElement>) => {
    const control =
      event.target instanceof Element
        ? event.target.closest("button, input")
        : null;

    if (!onEditFormula || (control && event.currentTarget.contains(control))) {
      return;
    }

    if (event.detail === 0) {
      // keyboard driven
      onEditFormula();
      return;
    }

    if (clickTimer.current !== undefined) {
      // a double-click renames instead
      window.clearTimeout(clickTimer.current);
      clickTimer.current = undefined;
      return;
    }

    clickTimer.current = window.setTimeout(() => {
      clickTimer.current = undefined;
      onEditFormula();
    }, DOUBLE_CLICK_MS);
  };

  return onEditFormula ? handleClick : undefined;
}
