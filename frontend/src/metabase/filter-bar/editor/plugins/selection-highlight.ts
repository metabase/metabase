import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

const SELECTED_SPEC = Symbol("filter-bar-selected");

/**
 * Decorates selected nodes
 * This exists because selected= prop on NodeViews only covers NodeSelection
 */
export const createSelectionHighlight = () =>
  Extension.create({
    name: "selectionHighlight",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          decorations: ({ doc, selection: { from, to } }) => {
            const decorations: Decoration[] = [];
            doc.nodesBetween(from, to, (node, pos) => {
              const end = pos + node.nodeSize;
              if (!node.isText && pos >= from && end <= to) {
                decorations.push(Decoration.node(pos, end, {}, SELECTED_SPEC));
              }
              return false;
            });
            return DecorationSet.create(doc, decorations);
          },
        },
      }),
    ],
  });

export const hasSelectionDecoration = (decorations: readonly Decoration[]) =>
  decorations.some((decoration) => decoration.spec === SELECTED_SPEC);
