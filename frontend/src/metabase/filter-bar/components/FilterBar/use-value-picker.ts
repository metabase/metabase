import type { Editor } from "@tiptap/core";
import { type Ref, useCallback, useState } from "react";
import _ from "underscore";

import {
  type ValuePickerInfo,
  commitDraftAtCaret,
  findDraftAt,
  getEditedPill,
  readTokens,
  returnToOperator,
  updateDraftValues,
} from "../../editor";
import { emptyTree, removeFilter, tokensToTrees } from "../../model";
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
    const result = tokensToTrees(readTokens<F>(editor));
    const tree = result.type === "ok" ? result.trees.at(treeIndex) : undefined;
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
      onChange: ({ values, shouldCommit }) => {
        updateDraftValues(editor, values, shouldCommit);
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
