import { type Editor, Extension, type Range } from "@tiptap/core";
import Suggestion, { type SuggestionProps } from "@tiptap/suggestion";
import { match } from "ts-pattern";

import type { BoolOpToken } from "../../../model";
import type { ColumnItem, FilterOperator } from "../../../types";
import { insertBoolOp } from "../../commands";
import { getStageAt } from "../../document";
import type { ExtensionContext } from "../../extensions";
import { commitFilter, pickColumn, pickOperator } from "../actions";
import { findPartStep } from "../read";

export type DraftPick<F> =
  | ColumnItem<F>
  | { type: "operator"; operator: FilterOperator }
  | { type: "boolOp"; boolOp: BoolOpToken["type"] };

export type DraftSuggestion<F> = {
  editor: Editor;
  range: Range;
  query: string;
  getCaretRect: () => DOMRect | null;
  pick: (item: DraftPick<F>) => void;
};

export const createDraftSuggestion = <F>(context: ExtensionContext<F>) => {
  const { onSuggestionChange: onChange, onSuggestionKeyDown: onKeyDown } =
    context;
  const pick = (editor: Editor, range: Range, item: DraftPick<F>) => {
    const stage = getStageAt(editor.state.doc, range.from);
    match(item)
      .with({ type: "column" }, ({ column, targetStage }) =>
        pickColumn(context, editor, range, column, targetStage ?? stage),
      )
      .with({ type: "filter" }, ({ filter }) =>
        commitFilter(context, editor, range, filter, stage),
      )
      .with({ type: "operator" }, ({ operator }) =>
        pickOperator(context, editor, range, operator),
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
    clientRect,
    command,
  }: SuggestionProps<DraftPick<F>, DraftPick<F>>) =>
    onChange({
      editor,
      range,
      query,
      getCaretRect: () => {
        const caret = editor.view.dom.querySelector("[data-caret-frame]");
        const frame = caret?.closest("[data-editing]") ?? caret;
        return frame?.getBoundingClientRect() ?? clientRect?.() ?? null;
      },
      pick: command,
    });

  return Extension.create({
    name: "draftSuggestion",
    priority: 1150,
    addProseMirrorPlugins() {
      return [
        Suggestion<DraftPick<F>, DraftPick<F>>({
          editor: this.editor,
          findSuggestionMatch: ({ $position }) => findPartStep($position),
          shouldShow: ({ editor }) => editor.isFocused,
          shouldResetDismissed: ({ transaction }) => transaction.docChanged,
          command: ({ editor, range, props }) => pick(editor, range, props),
          render: () => ({
            onStart: report,
            onUpdate: report,
            onKeyDown: ({ event }) => onKeyDown(event),
            onExit: () => onChange(null),
          }),
        }),
      ];
    },
  });
};
