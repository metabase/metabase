import { type Editor, Extension, type Range } from "@tiptap/core";
import Suggestion, { type SuggestionProps } from "@tiptap/suggestion";

import type { ExtensionContext } from "../../extensions";
import { onPickSuggestion } from "../actions";
import { findPartStep } from "../read";
import type { DraftPick } from "../types";

export type DraftSuggestion<F> = {
  editor: Editor;
  range: Range;
  query: string;
  getCaretRect: () => DOMRect | null;
  pick: (item: DraftPick<F>) => void;
};

export const createDraftSuggestion = <F>(context: ExtensionContext<F>) => {
  const { onSuggestionChange, onSuggestionKeyDown } = context;

  const report = ({
    editor,
    range,
    query,
    clientRect,
    command,
  }: SuggestionProps<DraftPick<F>, DraftPick<F>>) =>
    onSuggestionChange({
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
          command: ({ editor, range, props }) =>
            onPickSuggestion(context, editor, range, props),
          render: () => ({
            onStart: report,
            onUpdate: report,
            onKeyDown: ({ event }) => onSuggestionKeyDown(event),
            onExit: () => onSuggestionChange(null),
          }),
        }),
      ];
    },
  });
};
