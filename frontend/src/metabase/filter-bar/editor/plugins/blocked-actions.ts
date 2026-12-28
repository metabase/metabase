import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import { UNDO_HISTORY_PASSTHROUGH_PROPS } from "metabase/common/undo-history";

import { hasPendingEdits } from "../document";
import { isInDraftInput } from "../draft/read";

const HISTORY_INPUT_TYPES = ["historyUndo", "historyRedo"];

/**
 * Blocks browser native actions that could break the editor:
 * - Undo/Redo. The keys go to the page undo (the host's history) instead
 *   except if there are edits not pushed to host yet
 * - Cut, if not inside a draft input (a temporary measure until pill
 *   copy&paste actually works)
 */
export const createBlockedActions = () =>
  Extension.create({
    name: "blockedActions",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          attributes: (state) =>
            hasPendingEdits(state.doc) ? {} : UNDO_HISTORY_PASSTHROUGH_PROPS,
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
