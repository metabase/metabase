import { Extension } from "@tiptap/core";
import { deleteSelection } from "@tiptap/pm/commands";

/**
 * Replaces tiptap's `deleteSelection` command (used by Backspace, Delete, etc.) with ProseMirror's.
 * When all text in an inline node is selected, tiptap's implementation removes this node also,
 * instead of only its contents.
 * This is undesirable in filter-bar where draft inputs should not be deleted.
 */
export const createDeleteSelection = () =>
  Extension.create({
    name: "deleteSelection",
    addCommands: () => ({
      deleteSelection:
        () =>
        ({ state, dispatch }) =>
          deleteSelection(state, dispatch),
    }),
  });
