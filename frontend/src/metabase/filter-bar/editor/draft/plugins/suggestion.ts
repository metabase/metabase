import { type Editor, Extension, type Range } from "@tiptap/core";
import Suggestion, { type SuggestionProps } from "@tiptap/suggestion";
import { match } from "ts-pattern";

import { insertBoolOp } from "../../commands";
import { getContext } from "../../context";
import { getTreeIndexAt } from "../../document";
import {
  commitFilter,
  pickColumn,
  pickExternalEditor,
  pickOperator,
} from "../actions";
import { findPartStep } from "../read";
import type { DraftPick } from "../types";

export type DraftSuggestion<F> = {
  editor: Editor;
  range: Range;
  query: string;
  pick: (item: DraftPick<F>) => void;
};

export const createDraftSuggestion = <F>() => {
  const pick = (editor: Editor, range: Range, item: DraftPick<F>) => {
    const { doc } = editor.state;
    const treeIndex = getTreeIndexAt(doc, range.from);
    match(item)
      .with({ type: "column" }, ({ column, targetTree }) =>
        pickColumn(editor, range, column, targetTree ?? treeIndex),
      )
      .with({ type: "filter" }, ({ filter }) =>
        commitFilter(editor, range, filter, treeIndex),
      )
      .with(
        { type: "externalEditor" },
        ({ editor: externalEditor, targetTree }) =>
          pickExternalEditor(
            editor,
            range,
            {
              editor: externalEditor,
              targetTree: targetTree ?? treeIndex,
            },
            { editsDraftPill: true },
          ),
      )
      .with({ type: "operator" }, ({ operator }) =>
        pickOperator(editor, range, operator),
      )
      .with({ type: "boolOp" }, ({ boolOp }) =>
        insertBoolOp(
          { chain: () => editor.chain(), state: editor.state, range },
          boolOp,
        ),
      )
      .exhaustive();
  };

  const report = ({
    editor,
    range,
    query,
    command,
  }: SuggestionProps<DraftPick<F>, DraftPick<F>>) =>
    getContext<F>(editor).onSuggestionChange({
      editor,
      range,
      query,
      pick: command,
    });

  return Extension.create({
    name: "draftSuggestion",
    priority: 1150,
    addProseMirrorPlugins() {
      const { editor } = this;
      const context = () => getContext<F>(editor);
      return [
        Suggestion<DraftPick<F>, DraftPick<F>>({
          editor,
          findSuggestionMatch: ({ $position }) => findPartStep($position),
          shouldShow: ({ editor }) => editor.isFocused,
          shouldResetDismissed: ({ transaction }) => transaction.docChanged,
          command: ({ editor, range, props }) => pick(editor, range, props),
          render: () => ({
            onStart: report,
            onUpdate: report,
            onKeyDown: ({ event }) => context().onPopoverKeyDown(event),
            onExit: () => context().onSuggestionChange(null),
          }),
        }),
      ];
    },
  });
};
