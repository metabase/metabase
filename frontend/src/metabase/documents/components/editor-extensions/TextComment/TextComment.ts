import { Mark } from "@tiptap/core";
import type { MarkType, Node as ProseMirrorNode } from "@tiptap/pm/model";
import { Plugin, PluginKey } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";
import type { Editor } from "@tiptap/react";
import cx from "classnames";

import S from "./TextComment.module.css";

declare module "@tiptap/core" {
  interface EditorEvents {
    /** The comment shortcut was pressed. */
    addTextComment: [];
    /** Commented text was clicked; carries the comment thread's child target id. */
    openTextComment: string;
  }
}

const ID_ATTRIBUTE = "data-text-comment-id";

export interface TextCommentHighlights {
  /** Child target ids of the comment threads whose text is highlighted. */
  ids: ReadonlySet<string>;
  /** The thread that is open or hovered; its text stands out from the rest. */
  activeId?: string;
}

interface TextCommentPluginState {
  highlights: TextCommentHighlights;
  decorations: DecorationSet;
}

const NO_HIGHLIGHTS: TextCommentHighlights = { ids: new Set() };

const pluginKey = new PluginKey<TextCommentPluginState>("textComment");

function buildDecorations(
  doc: ProseMirrorNode,
  type: MarkType,
  { ids, activeId }: TextCommentHighlights,
) {
  if (ids.size === 0) {
    return DecorationSet.empty;
  }
  const decorations: Decoration[] = [];
  doc.descendants((node, pos) => {
    if (!node.isInline) {
      return;
    }
    for (const mark of node.marks) {
      const { id } = mark.attrs;
      if (mark.type === type && ids.has(id)) {
        decorations.push(
          Decoration.inline(pos, pos + node.nodeSize, {
            class: cx(S.highlight, { [S.active]: id === activeId }),
          }),
        );
      }
    }
  });
  return DecorationSet.create(doc, decorations);
}

/** Chooses which comment threads have their text highlighted in the editor. */
export function setTextCommentHighlights(
  editor: Editor,
  highlights: TextCommentHighlights,
) {
  editor.view.dispatch(
    editor.state.tr
      .setMeta(pluginKey, highlights)
      .setMeta("addToHistory", false),
  );
}

/**
 * Anchors a comment thread to a range of text. The mark only records the
 * thread's child target id; whether the text is highlighted depends on
 * {@link setTextCommentHighlights}, so resolved threads leave no trace.
 */
export const TextComment = Mark.create({
  name: "textComment",

  // Typing at the end of commented text should not extend the comment.
  inclusive: false,

  // Comments may overlap, so marks with different ids coexist on the same text.
  excludes: "",

  addAttributes() {
    return {
      id: {
        default: null,
        parseHTML: (element) => element.getAttribute(ID_ATTRIBUTE),
        renderHTML: (attributes) => ({ [ID_ATTRIBUTE]: attributes.id }),
      },
    };
  },

  parseHTML() {
    return [{ tag: `span[${ID_ATTRIBUTE}]` }];
  },

  renderHTML({ HTMLAttributes }) {
    return ["span", HTMLAttributes, 0];
  },

  addKeyboardShortcuts() {
    return {
      "Mod-Shift-m": () => {
        this.editor.emit("addTextComment");
        return true;
      },
    };
  },

  addProseMirrorPlugins() {
    const { editor, type } = this;

    return [
      new Plugin<TextCommentPluginState>({
        key: pluginKey,
        state: {
          init: () => ({
            highlights: NO_HIGHLIGHTS,
            decorations: DecorationSet.empty,
          }),
          apply(tr, previous) {
            const highlights: TextCommentHighlights =
              tr.getMeta(pluginKey) ?? previous.highlights;
            if (highlights === previous.highlights && !tr.docChanged) {
              return previous;
            }
            return {
              highlights,
              decorations: buildDecorations(tr.doc, type, highlights),
            };
          },
        },
        props: {
          decorations: (state) => pluginKey.getState(state)?.decorations,
          handleClick: (view, _pos, event) => {
            const ids = pluginKey.getState(view.state)?.highlights.ids;
            const selector = `[${ID_ATTRIBUTE}]`;
            let element =
              event.target instanceof Element
                ? event.target.closest(selector)
                : null;
            // Overlapping comments nest; open the innermost highlighted one.
            while (element && ids) {
              const id = element.getAttribute(ID_ATTRIBUTE);
              if (id && ids.has(id)) {
                editor.emit("openTextComment", id);
                break;
              }
              element = element.parentElement?.closest(selector) ?? null;
            }
            return false;
          },
        },
      }),
    ];
  },
});
