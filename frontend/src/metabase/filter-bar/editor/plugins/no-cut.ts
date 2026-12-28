import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import { isInDraftInput } from "../draft/read";

/**
 * Blocks browser native Cut if not inside a draft input
 * (This is a temporary measure until pill copy&paste actually works)
 */
export const createNoCut = () =>
  Extension.create({
    name: "noCut",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          handleDOMEvents: {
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
