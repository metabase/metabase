import type { Editor } from "@tiptap/core";
import { type Ref, useCallback, useState } from "react";
import _ from "underscore";

import {
  type ExtensionContext,
  type ValuePickerInfo,
  findDraftAt,
  getEditedPill,
  returnToOperator,
  updateDraftValues,
} from "../../editor";
import type { FilterBarAdapter, KeyHandler } from "../../types";
import type { ValuePickerView } from "../FilterPopover/types";

export const useValuePicker = <F>(
  adapter: FilterBarAdapter<F>,
  popoverKeyHandlerRef: Ref<KeyHandler>,
) => {
  const [info, setInfo] = useState<ValuePickerInfo | null>(null);

  const update = useCallback(
    (next: ValuePickerInfo | null) =>
      setInfo((previous) => (_.isEqual(previous, next) ? previous : next)),
    [],
  );

  const getEditedFilter = (editor: Editor): F | undefined => {
    const draft = findDraftAt(editor.state.selection.$from);
    return draft ? getEditedPill<F>(draft.node)?.filter : undefined;
  };

  const render = (
    editor: Editor,
    context: ExtensionContext<F>,
  ): ValuePickerView | null => {
    if (!info) {
      return null;
    }
    const ownsFocus = info.parts.operator.valueKind === "picker";
    const content = adapter.tree(info.targetTree).renderValuePicker?.({
      parts: info.parts,
      filter: getEditedFilter(editor),
      query: info.query,
      inputIndex: info.inputIndex,
      keys: popoverKeyHandlerRef,
      onChange: ({ values, shouldCommit }) => {
        updateDraftValues(context, editor, values, shouldCommit);
        if (ownsFocus && shouldCommit) {
          editor.commands.focus();
        }
      },
      onBack: () => {
        returnToOperator(editor);
        editor.commands.focus();
      },
    });
    return content ? { content, ownsFocus } : null;
  };

  return {
    update,
    render,
  };
};
