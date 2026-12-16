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
    const { target, currentTarget } = event;
    // clicks in the chip's menus bubble here too, through their portals
    const isOnChip =
      target instanceof Element && currentTarget.contains(target);
    const control = isOnChip ? target.closest("button, input") : null;

    if (
      !onEditFormula ||
      !isOnChip ||
      (control && currentTarget.contains(control))
    ) {
      return;
    }

    if (event.detail === 0) {
      // keyboard driven
      onEditFormula();
      return;
    }

    window.clearTimeout(clickTimer.current);
    // a double-click renames instead
    if (event.detail === 1) {
      clickTimer.current = window.setTimeout(onEditFormula, DOUBLE_CLICK_MS);
    }
  };

  return onEditFormula ? handleClick : undefined;
}
