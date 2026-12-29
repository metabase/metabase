import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

/** Blocks browser native Undo/Redo which could break the editor */
export const createNoUndo = () =>
  Extension.create({
    name: "noUndo",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          handleDOMEvents: {
            beforeinput: (_view, event) => {
              if (
                event.inputType === "historyUndo" ||
                event.inputType === "historyRedo"
              ) {
                event.preventDefault();
                return true;
              }

              return false;
            },
          },
        },
      }),
    ],
  });
