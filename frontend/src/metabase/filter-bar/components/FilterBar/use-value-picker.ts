import type { Editor } from "@tiptap/core";
import { type Ref, useCallback, useState } from "react";
import _ from "underscore";

import {
  type ValuePickerInfo,
  commitDraftAtCaret,
  findDraftAt,
  getEditedPill,
  readTrees,
  returnToOperator,
  updateDraftValues,
} from "../../editor";
import { emptyTree, removeFilter } from "../../model";
import type { FilterBarAdapter, FilterTree, KeyHandler } from "../../types";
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

  const getOtherFilters = (
    editor: Editor,
    treeIndex: number,
  ): FilterTree<F> | undefined => {
    const draft = findDraftAt(editor.state.selection.$from);
    const editedPill = draft ? getEditedPill<F>(draft.node) : null;
    const tree = readTrees<F>(editor)?.at(treeIndex);
    return editedPill && tree
      ? (removeFilter(tree, editedPill.filter) ?? emptyTree())
      : undefined;
  };

  const render = (editor: Editor): ValuePickerView | null => {
    if (!info) {
      return null;
    }
    const ownsFocus = info.parts.operator.valueKind === "picker";
    const content = adapter.tree(info.targetTree).renderValuePicker?.({
      parts: info.parts,
      otherFilters: getOtherFilters(editor, info.targetTree),
      query: info.query,
      inputIndex: info.inputIndex,
      keys: popoverKeyHandlerRef,
      onChange: ({ values, inputIndex, shouldCommit }) => {
        updateDraftValues(editor, values, shouldCommit, inputIndex);
        if (ownsFocus && shouldCommit) {
          editor.commands.focus();
        }
      },
      onApply: () => commitDraftAtCaret(editor, true),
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
