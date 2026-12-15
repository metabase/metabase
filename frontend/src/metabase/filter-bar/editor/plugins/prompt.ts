import { Extension } from "@tiptap/core";
import { type EditorState, Plugin, TextSelection } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";
import { t } from "ttag";

type PromptKind = "long" | "short";

const getPromptText = (kind: PromptKind) =>
  kind === "long" ? t`Start typing to add a filter…` : t`Add a filter…`;

const isEmptyBar = ({ doc }: EditorState) => doc.childCount === 0;

const isCaretAtEnd = ({ doc, selection }: EditorState) =>
  selection instanceof TextSelection &&
  selection.empty &&
  selection.head === doc.content.size;

const getPromptKind = (state: EditorState): PromptKind | null => {
  if (isEmptyBar(state)) {
    return "long";
  }
  return isCaretAtEnd(state) ? "short" : null;
};

/** Adds hint text at the end of the Bar (like an input's placeholder) */
export const createPrompt = (className: string) =>
  Extension.create({
    name: "prompt",
    addProseMirrorPlugins: () => [
      new Plugin({
        props: {
          decorations: (state) => {
            const kind = getPromptKind(state);
            if (!kind) {
              return DecorationSet.empty;
            }
            return DecorationSet.create(state.doc, [
              Decoration.widget(
                state.doc.content.size,
                () => {
                  const element = document.createElement("span");
                  element.className = className;
                  element.contentEditable = "false";
                  element.dataset.prompt = kind;
                  element.dataset.promptText = getPromptText(kind);
                  return element;
                },
                {
                  key: `prompt-${kind}`,
                  // after the caret widget at the same position
                  side: 1,
                  ignoreSelection: true,
                },
              ),
            ]);
          },
        },
      }),
    ],
  });
