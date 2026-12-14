import { useWindowEvent } from "@mantine/hooks";

import { PROTOTYPE_VERSION, usePrototypeSetting } from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";

import { duplicateCard, removeCardFromDashboard } from "../../actions";
import { SIDEBAR_NAME } from "../../constants";
import { useDashboardContext } from "../../context";
import { getDashcards } from "../../selectors";
import { stepDashboardHistory } from "../../undo-history";

import { setDashboardMode, useDashboardMode } from "./dashboard-mode";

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

// Space presses what has the focus when that is a button, a link or a checkbox. The option of a
// switch (a radio) does nothing on Space, so the key stays free there, e.g. right after a click
// on the Build / Style switch itself.
const SPACE_KEY_SELECTOR = [
  "button",
  "a[href]",
  "summary",
  "[role='button']",
  "[role='checkbox']",
  "[role='switch']",
  "[role='tab']",
  "[role='menuitem']",
  "[role='option']",
].join(", ");

const usesSpaceKey = (target: EventTarget | null) => {
  if (!(target instanceof Element)) {
    return false;
  }
  const isSwitchOption =
    target instanceof HTMLInputElement && target.type === "radio";
  return (
    target.closest(SPACE_KEY_SELECTOR) != null ||
    (!isSwitchOption && usesOwnKeys(target))
  );
};

/**
 * PROTOTYPE (Version B): keys for the selected card while a dashboard is edited. The selected
 * card is the one the "Card" side panel is open on. Backspace or Delete removes it, as its
 * "Delete" button does. Cmd/Ctrl+D makes a copy of it, as its "Duplicate" button does.
 * Cmd/Ctrl+Z undoes a change to the dashboard, and Cmd/Ctrl+Shift+Z redoes it.
 * Space switches between "Build" and "Style", as the switch in the dashboard's header does.
 */
export function useCardShortcuts() {
  const dispatch = useDispatch();
  const { isEditing, sidebar } = useDashboardContext();
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  const dashcards = useSelector(getDashcards);

  const selectedId =
    sidebar.name === SIDEBAR_NAME.cardQuery ? sidebar.props.dashcardId : null;
  const isEnabled = isEditing && version !== "a";
  const mode = useDashboardMode();

  useWindowEvent("keydown", (event) => {
    if (!isEnabled || event.repeat) {
      return;
    }
    const hasModifier =
      event.metaKey || event.ctrlKey || event.altKey || event.shiftKey;
    if (event.key === " " && !hasModifier) {
      if (!usesSpaceKey(event.target)) {
        // not the page's scroll
        event.preventDefault();
        setDashboardMode(mode === "build" ? "style" : "build");
      }
      return;
    }
    if (usesOwnKeys(event.target)) {
      return;
    }
    const selected = selectedId == null ? null : dashcards[selectedId];
    const isCommand = (event.metaKey || event.ctrlKey) && !event.altKey;
    const key = event.key.toLowerCase();

    if (isCommand && key === "z") {
      event.preventDefault();
      dispatch(stepDashboardHistory(event.shiftKey ? "redo" : "undo"));
      return;
    }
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
    if (isCommand && key === "d" && !event.shiftKey) {
      if (selected != null && !selected.isRemoved) {
        // not the browser's bookmark
        event.preventDefault();
        dispatch(duplicateCard({ id: selected.id }));
      }
    }
  });
}
