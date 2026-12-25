import { useLayoutEffect, useState } from "react";

/**
 * PROTOTYPE: in "Card builder", the side panel is as tall as the window, less the "You're editing
 * this dashboard" bar. So the dashboard (Dashboard.tsx) has a place for that bar above both the
 * header and the side panel, and the header, which owns the bar, renders it there.
 */
export const EDIT_BAR_SLOT_ID = "dashboard-edit-bar-slot";

/** The place for the bar, once the dashboard has rendered it. */
export function useEditBarSlot() {
  const [slot, setSlot] = useState<HTMLElement | null>(null);
  useLayoutEffect(() => {
    setSlot(document.getElementById(EDIT_BAR_SLOT_ID));
  }, []);
  return slot;
}
