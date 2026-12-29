import { Extension } from "@tiptap/core";
import { Plugin, TextSelection } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

export const createCaret = (className: string) =>
  Extension.create({
    name: "caret",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          decorations: ({ doc, selection }) => {
            const hasCaret =
              selection instanceof TextSelection || selection.empty;
            if (!hasCaret) {
              return DecorationSet.empty;
            }
            const createElement = () => {
              const element = document.createElement("span");
              element.className = className;
              const frame = document.createElement("span");
              frame.dataset.caretFrame = "";
              element.append(frame);
              return element;
            };
            return DecorationSet.create(doc, [
              Decoration.widget(selection.head, createElement, {
                key: `caret-${selection.head}`,
              }),
            ]);
          },
        },
      }),
    ],
  });
