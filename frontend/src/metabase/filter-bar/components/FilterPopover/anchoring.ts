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

export const getPillRectAt = (editor: Editor, pos: number) =>
  getRangeRect(editor, getPillRangeAt(editor, pos));

export const getCaretAnchorRect = (editor: Editor) => {
  const caret = editor.view.dom.querySelector("[data-caret-frame]");
  const frame = caret?.closest("[data-editing]") ?? caret;
  return frame?.getBoundingClientRect() ?? null;
};
