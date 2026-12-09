import { type Editor, Extension, findChildren } from "@tiptap/core";
import { type EditorState, Plugin } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

import type { ExtensionContext } from "../../extensions";
import { isValueNode } from "../../nodes/types";
import { placeDraftInput } from "../layout";
import { findDraftAt, getCaretInput, getInputs, readDraft } from "../read";
import type { ValuePickerInfo } from "../types";

import { abandonDraft } from "./lifecycle";

const readValuePickerInfo = (editor: Editor): ValuePickerInfo | null => {
  const caret = getCaretInput(editor);
  if (!caret) {
    return null;
  }
  const { step, column, operator, values, texts } = readDraft(caret.draft);
  const hasValues = operator?.operator.valueKind !== "none";
  if (step !== "value" || !column || !operator || !hasValues) {
    return null;
  }
  return {
    targetTree: column.targetTree,
    parts: { column: column.column, operator: operator.operator, values },
    query: texts[caret.index] ?? "",
    inputIndex: caret.index,
  };
};

export const hasFocusedValuePicker = (editor: Editor) => {
  const info = readValuePickerInfo(editor);
  return info?.parts.operator.valueKind === "picker";
};

export const dismissValuePicker = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    editor.view.dispatch(abandonDraft(editor.state.tr, draft));
  }
};

/** Takes the draft from its values back to the operator, as Shift-Tab does */
export const returnToOperator = (editor: Editor) => {
  const draft = findDraftAt(editor.state.selection.$from);
  if (draft) {
    placeDraftInput(editor, draft, readDraft(draft), "operator");
  }
};

// HACK: displays the previous (edited) value as if it was typed in the input
// for visual consistency between `picker` and `single` values
const createPickedValueDecorations = <F>(
  context: ExtensionContext<F>,
  { doc, selection }: EditorState,
) => {
  const draft = findDraftAt(selection.$from);
  if (!draft) {
    return DecorationSet.empty;
  }
  const { step, operator, valuesPart } = readDraft(draft);
  const [valueNode] = findChildren(draft.node, isValueNode);
  const input = getInputs(draft).at(-1);
  const isPicker = operator?.operator.valueKind === "picker";
  if (step !== "value" || !isPicker || !valuesPart || !valueNode || !input) {
    return DecorationSet.empty;
  }
  const valueFrom = draft.pos + 1 + valueNode.pos;
  const text = context
    .getAdapter()
    .tree(valuesPart.targetTree)
    .formatValues(valuesPart.parts);
  return DecorationSet.create(doc, [
    Decoration.node(valueFrom, valueFrom + valueNode.node.nodeSize, {
      "data-hidden": "true",
    }),
    // before the caret, which is at the same position
    Decoration.widget(
      input.from,
      () => {
        const element = document.createElement("span");
        element.textContent = text;
        return element;
      },
      {
        side: -1,
        key: `picked-value-${text}`,
      },
    ),
  ]);
};

/** Forwards keystrokes and editor state to the value picker */
export const createDraftValuePicker = <F>(context: ExtensionContext<F>) =>
  Extension.create({
    name: "draftValuePicker",
    priority: 1170,
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          view: () => ({
            update: () => {
              const info = readValuePickerInfo(editor);
              const isVisible =
                editor.isFocused || info?.parts.operator.valueKind === "picker";
              context.onValuePickerChange(isVisible ? info : null);
            },
            destroy: () => context.onValuePickerChange(null),
          }),
          props: {
            handleKeyDown: (_view, event) =>
              !event.isComposing &&
              readValuePickerInfo(editor) !== null &&
              context.onPopoverKeyDown(event),
            // the value is edited in the picker; the input only holds the caret
            handleTextInput: () => hasFocusedValuePicker(editor),
            decorations: (state) =>
              createPickedValueDecorations(context, state),
          },
        }),
      ];
    },
  });
