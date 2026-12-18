import { Extension } from "@tiptap/core";
import { type EditorState, Plugin, TextSelection } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";
import { jt, t } from "ttag";

import { getContext } from "../context";
import { findLooseTextAt } from "../draft/read";

type PromptKind = "long" | "short";

const createPromptElement = (
  className: string,
  kind: PromptKind,
  hotkey?: string,
) => {
  const element = document.createElement("span");
  element.className = className;
  element.dataset.prompt = kind;
  if (kind === "long" && hotkey !== undefined) {
    const key = document.createElement("kbd");
    key.textContent = hotkey;
    element.append(
      ...[jt`Start typing or press ${key} to add a filter`].flat(),
    );
  } else {
    element.dataset.promptText =
      kind === "long" ? t`Start typing to add a filter` : t`Add a filter`;
  }
  return element;
};

const isEmptyBar = ({ doc }: EditorState) => doc.childCount === 0;

const isCaretAtEnd = ({ doc, selection }: EditorState) =>
  selection instanceof TextSelection &&
  selection.empty &&
  selection.head === doc.content.size;

const getPromptKind = (state: EditorState): PromptKind | null => {
  if (isEmptyBar(state)) {
    return "long";
  }
  return isCaretAtEnd(state) && !findLooseTextAt(state.selection.$head)
    ? "short"
    : null;
};

/** Adds hint text at the end of the Bar (like an input's placeholder) */
export const createPrompt = (className: string) =>
  Extension.create({
    name: "prompt",
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          props: {
            decorations: (state) => {
              const kind = getPromptKind(state);
              if (!kind) {
                return DecorationSet.empty;
              }
              const { focusHotkey } = getContext(editor);
              const hotkey = editor.isFocused ? undefined : focusHotkey;
              return DecorationSet.create(state.doc, [
                Decoration.widget(
                  state.doc.content.size,
                  () => createPromptElement(className, kind, hotkey),
                  {
                    key: `prompt-${kind}-${hotkey}`,
                    // after the caret widget at the same position
                    side: 1,
                    ignoreSelection: true,
                  },
                ),
              ]);
            },
          },
        }),
      ];
    },
  });
