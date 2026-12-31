import { type HotkeyItem, useHotkeys } from "@mantine/hooks";
import { useMemo } from "react";

import { useUndoHistory } from "./UndoHistoryContext";

const PASSTHROUGH_ATTRIBUTE = "data-undo-history-passthrough";

/**
 * Spread on a text input that sends the keys to the page undo while the input is empty, or on a
 * rich-text editor that sends them for as long as it has the attributes.
 */
export const UNDO_HISTORY_PASSTHROUGH_PROPS = {
  [PASSTHROUGH_ATTRIBUTE]: "true",
};

const OVERLAY_SELECTOR = '[role="dialog"], [aria-modal="true"]';

const RICH_TEXT_SELECTOR = [
  '[contenteditable]:not([contenteditable="false"])',
  '[role="textbox"]',
].join(", ");

const TEXT_INPUT_TYPES = new Set([
  "text",
  "search",
  "email",
  "url",
  "tel",
  "password",
  "number",
]);

// Only a field with editable text has its own browser undo. Focus stays on checkboxes, switches and
// read-only inputs (for example a Mantine `Select`) after a change, and the page undo must work there.
const isEditableTextInput = (target: Element) =>
  (target instanceof HTMLTextAreaElement ||
    (target instanceof HTMLInputElement &&
      TEXT_INPUT_TYPES.has(target.type))) &&
  !target.readOnly;

const isTextField = (target: Element) =>
  isEditableTextInput(target) || target.closest(RICH_TEXT_SELECTOR) !== null;

const isEmptyPassthroughField = (target: Element) =>
  (target instanceof HTMLInputElement ||
    target instanceof HTMLTextAreaElement) &&
  target.hasAttribute(PASSTHROUGH_ATTRIBUTE) &&
  target.value === "";

const isPassthroughRichText = (target: Element) =>
  target.closest(RICH_TEXT_SELECTOR)?.hasAttribute(PASSTHROUGH_ATTRIBUTE) ??
  false;

const shouldUsePageUndo = (target: EventTarget | null) => {
  if (!(target instanceof Element)) {
    return true;
  }
  if (target.closest(OVERLAY_SELECTOR) !== null) {
    return false;
  }
  return (
    !isTextField(target) ||
    isEmptyPassthroughField(target) ||
    isPassthroughRichText(target)
  );
};

const isModalOpen = () =>
  document.querySelector('[aria-modal="true"]') !== null;

const HOTKEY_OPTIONS = { preventDefault: false };

/**
 * Binds Cmd/Ctrl+Z to undo, and Cmd/Ctrl+Shift+Z and Ctrl+Y to redo, for the nearest `UndoHistoryProvider`.
 * The keys are ignored while a modal is open, and when they come from a dialog or a popover.
 * They are also ignored in a text field, which keeps its own text undo. A text input
 * with `UNDO_HISTORY_PASSTHROUGH_PROPS` propagates keys press to the page while it is empty,
 * and a rich-text editor propagates them while it has the attributes.
 */
export function UndoHistoryShortcuts() {
  const { canUndo, canRedo, undo, redo } = useUndoHistory();

  const hotkeys = useMemo((): HotkeyItem[] => {
    // The default action is blocked also when there is nothing to undo: the browser undo is document-wide and
    // would change a text field that does not have focus.
    const handle =
      (canRun: boolean, action: () => void) => (event: KeyboardEvent) => {
        if (!shouldUsePageUndo(event.target) || isModalOpen()) {
          return;
        }
        event.preventDefault();
        if (canRun) {
          action();
        }
      };
    return [
      ["mod+Z", handle(canUndo, undo), HOTKEY_OPTIONS],
      ["mod+shift+Z", handle(canRedo, redo), HOTKEY_OPTIONS],
      ["ctrl+Y", handle(canRedo, redo), HOTKEY_OPTIONS],
    ];
  }, [canUndo, canRedo, undo, redo]);

  useHotkeys(hotkeys, [], true);

  return null;
}
