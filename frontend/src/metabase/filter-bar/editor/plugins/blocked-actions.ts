import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import { isInDraftInput } from "../draft/read";

const HISTORY_INPUT_TYPES = ["historyUndo", "historyRedo"];

/**
 * Blocks browser native actions that could break the editor:
 * - Undo/Redo
 * - Cut, if not inside a draft input (a temporary measure until pill
 *   copy&paste actually works)
 */
export const createBlockedActions = () =>
  Extension.create({
    name: "blockedActions",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          handleDOMEvents: {
            beforeinput: (_view, event) => {
              if (!HISTORY_INPUT_TYPES.includes(event.inputType)) {
                return false;
              }
              event.preventDefault();
              return true;
            },
            cut: (view, event) => {
              if (isInDraftInput(view.state.selection)) {
                return false;
              }
              event.preventDefault();
              return true;
            },
          },
        },
      }),
    ],
  });
