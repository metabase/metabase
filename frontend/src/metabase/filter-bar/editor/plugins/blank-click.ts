import { clamp } from "@mantine/hooks";
import { Extension } from "@tiptap/core";
import { Plugin, TextSelection } from "@tiptap/pm/state";
import type { EditorView } from "@tiptap/pm/view";

import { findDraftAt } from "../draft/read";

import { POINTER_META } from "./selection";

// A blank click should never edit a draft, so move past the end of it if needed
const getPosOutsideDraft = (view: EditorView, pos: number) => {
  const draft = findDraftAt(view.state.doc.resolve(pos));
  if (!draft) {
    return pos;
  }
  const end = draft.pos + draft.node.nodeSize;
  return pos - draft.pos < end - pos ? draft.pos : end;
};

const placeCaretFromBlank = (view: EditorView, event: MouseEvent) => {
  if (event.target !== view.dom) {
    return false;
  }
  const rect = view.dom.getBoundingClientRect();
  const result = view.posAtCoords({
    left: clamp(event.clientX, rect.left, rect.right),
    top: clamp(event.clientY, rect.top + 1, rect.bottom - 1),
  });
  if (!result) {
    return false;
  }
  event.preventDefault();
  view.focus();
  view.dispatch(
    view.state.tr
      .setSelection(
        TextSelection.create(
          view.state.doc,
          getPosOutsideDraft(view, result.pos),
        ),
      )
      .setMeta(POINTER_META, true),
  );
  return true;
};

export const createBlankClick = () =>
  Extension.create({
    name: "blankClick",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          handleDOMEvents: {
            mousedown: placeCaretFromBlank,
          },
        },
      }),
    ],
  });
