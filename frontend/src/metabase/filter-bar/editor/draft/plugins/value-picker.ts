import { type Editor, Extension, findChildren } from "@tiptap/core";
import { type EditorState, Plugin } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";

import { isValueNode } from "../../nodes/types";
import { getExtensionContext } from "../../plugins/context";
import { findDraftAt, getInputs, readDraft } from "../read";
import { hasFocusedValuePicker, readValuePickerInfo } from "../value-picker";

// HACK: displays the previous (edited) value as if it was typed in the input
// for visual consistency between `picker` and `single` values
const createPickedValueDecorations = (
  editor: Editor,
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
  const text = getExtensionContext(editor)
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
export const createDraftValuePicker = () =>
  Extension.create({
    name: "draftValuePicker",
    priority: 1170,
    addProseMirrorPlugins() {
      const { editor } = this;
      const context = () => getExtensionContext(editor);
      return [
        new Plugin({
          view: () => ({
            update: () => {
              const info = readValuePickerInfo(editor);
              const isVisible =
                editor.isFocused || info?.parts.operator.valueKind === "picker";
              context().onValuePickerChange(isVisible ? info : null);
            },
            destroy: () => context().onValuePickerChange(null),
          }),
          props: {
            handleKeyDown: (_view, event) =>
              !event.isComposing &&
              readValuePickerInfo(editor) !== null &&
              context().onPopoverKeyDown(event),
            // the value is edited in the picker; the input only holds the caret
            handleTextInput: () => hasFocusedValuePicker(editor),
            decorations: (state) => createPickedValueDecorations(editor, state),
          },
        }),
      ];
    },
  });
