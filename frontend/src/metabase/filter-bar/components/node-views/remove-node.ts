import type { Editor } from "@tiptap/core";

import { getContext } from "../../editor";

/** Removes a node and keeps the focus state of the bar: a focused bar stays focused, an unfocused one is settled as on blur */
export const removeNode = (editor: Editor, deleteNode: () => void) => {
  const isFocused = editor.isFocused;
  deleteNode();
  if (isFocused) {
    editor.commands.focus();
  } else {
    getContext(editor).settle(editor);
  }
};
