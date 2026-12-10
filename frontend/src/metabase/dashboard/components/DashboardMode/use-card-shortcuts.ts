import { useWindowEvent } from "@mantine/hooks";
import { useRef } from "react";

import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import type { DashCardId } from "metabase-types/api";

import { duplicateCard, removeCardFromDashboard } from "../../actions";
import { SIDEBAR_NAME } from "../../constants";
import { useDashboardContext } from "../../context";
import { getDashcards } from "../../selectors";

// Where a key press belongs to what has the focus, and not to the canvas: typing, and anything
// open over the page (a menu, a popover, a modal)
const OWN_KEYS_SELECTOR = [
  "input",
  "textarea",
  "select",
  "[contenteditable]:not([contenteditable='false'])",
  "[role='dialog']",
  "[role='menu']",
  "[role='listbox']",
].join(", ");

const usesOwnKeys = (target: EventTarget | null) =>
  target instanceof Element && target.closest(OWN_KEYS_SELECTOR) != null;

const hasSelectedText = () => {
  const selection = window.getSelection();
  return selection != null && !selection.isCollapsed;
};

/**
 * PROTOTYPE (Version B): keys for the selected card while a dashboard is edited. The selected
 * card is the one the "Card" side panel is open on. Backspace or Delete removes it, as its
 * "Delete" button does. Cmd/Ctrl+C remembers it, and Cmd/Ctrl+V then makes a copy of it, as its
 * "Duplicate" button does. The copy is remembered in the app only, not on the clipboard.
 */
export function useCardShortcuts() {
  const dispatch = useDispatch();
  const { isEditing, sidebar } = useDashboardContext();
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const dashcards = useSelector(getDashcards);
  const copiedIdRef = useRef<DashCardId | null>(null);

  const selectedId =
    sidebar.name === SIDEBAR_NAME.cardQuery ? sidebar.props.dashcardId : null;
  const isEnabled = isEditing && version !== "a";

  useWindowEvent("keydown", (event) => {
    if (!isEnabled || event.repeat || usesOwnKeys(event.target)) {
      return;
    }
    const selected = selectedId == null ? null : dashcards[selectedId];
    const isCommand = (event.metaKey || event.ctrlKey) && !event.altKey;
    const key = event.key.toLowerCase();

    if (!isCommand && (key === "backspace" || key === "delete")) {
      if (selected != null && !selected.isRemoved) {
        event.preventDefault();
        dispatch(
          removeCardFromDashboard({
            dashcardId: selected.id,
            cardId: selected.card_id,
          }),
        );
      }
      return;
    }
    // copying text that is selected on the page stays the browser's
    if (isCommand && key === "c" && selected != null && !hasSelectedText()) {
      copiedIdRef.current = selected.id;
      return;
    }
    if (isCommand && key === "v" && !event.shiftKey) {
      const copied =
        copiedIdRef.current == null ? null : dashcards[copiedIdRef.current];
      if (copied != null && !copied.isRemoved) {
        // no paste event: the dashboard's own paste of a chart doesn't run as well
        event.preventDefault();
        dispatch(duplicateCard({ id: copied.id }));
      }
    }
  });
}
