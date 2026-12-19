import type { Editor, Range } from "@tiptap/core";

import { getPillRangeAt } from "../../editor";

const getRangeRect = (editor: Editor, range: Range) => {
  const dom = editor.view.nodeDOM(range.from);
  if (dom instanceof Element && range.to > range.from) {
    return dom.getBoundingClientRect();
  }
  const { top, bottom, left } = editor.view.coordsAtPos(range.from);
  return new DOMRect(left, top, 0, bottom - top);
};

export const getPillRectAt = (editor: Editor, pos: number): DOMRect =>
  getRangeRect(editor, getPillRangeAt(editor, pos));

export const getCaretAnchorRect = (editor: Editor): DOMRect => {
  const caret = editor.view.dom.querySelector("[data-caret-frame]");
  const frame = caret?.closest("[data-editing]") ?? caret;
  if (frame) {
    return frame.getBoundingClientRect();
  }

  // If we hit this fallback, something went wrong...
  const { head } = editor.state.selection;
  return getRangeRect(editor, { from: head, to: head });
};
