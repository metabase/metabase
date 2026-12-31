import { type Editor, Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";

import { parseCsv } from "metabase/utils/csv";

import { getContext } from "../../context";
import { setDraftValues } from "../layout";
import { parseValues } from "../parse-values";
import { addListValues, findDraftAt, isInDraftInput, readDraft } from "../read";
import type { DraftPos } from "../types";

// Lines and the tab-separated cells of a spreadsheet copy
const CELL_SEPARATOR = /\r\n?|\n|\t/;

const TRAILING_COMMA = /\s*,$/;

const parseCell = (text: string) => {
  const cell = text.trim().replace(TRAILING_COMMA, "");
  const values = parseCsv(cell);
  return values.length === 1 ? values[0] : cell;
};

const splitCells = (text: string) =>
  text
    .split(CELL_SEPARATOR)
    .map(parseCell)
    .filter((cell) => cell !== "");

const isListValueStep = (draft: DraftPos) => {
  const { step, operator } = readDraft(draft);
  return step === "value" && operator?.operator.valueKind === "multi";
};

const parsePastedValues = (
  editor: Editor,
  draft: DraftPos,
  cells: readonly string[],
) => {
  const { step, column } = readDraft(draft);
  if (step !== "value" || !column) {
    return cells;
  }
  const adapter = getContext(editor).getAdapter().tree(column.targetTree);
  return adapter.parsePastedValues?.(column.column, cells) ?? cells;
};

/** Each cell becomes a list value, and so does the text typed around the selection, like on `,` */
const pasteListValues = (
  editor: Editor,
  draft: DraftPos,
  pastedValues: readonly string[],
) => {
  const { $from, $to } = editor.state.selection;
  const before = $from.parent.textBetween(0, $from.parentOffset);
  const after = $to.parent.textBetween(
    $to.parentOffset,
    $to.parent.content.size,
  );
  const values = addListValues(readDraft(draft).values, [
    ...parseValues(before),
    ...pastedValues,
    ...parseValues(after),
  ]);
  return setDraftValues(editor, draft, values);
};

const pasteJoinedValues = (editor: Editor, values: readonly string[]) => {
  const { from, to } = editor.state.selection;
  editor.view.dispatch(editor.state.tr.insertText(values.join(", "), from, to));
  return true;
};

const handlePaste = (editor: Editor, event: ClipboardEvent) => {
  const text = event.clipboardData?.getData("text/plain") ?? "";
  const { selection } = editor.state;
  const draft = findDraftAt(selection.$from);
  if (!draft || !isInDraftInput(selection)) {
    return false;
  }
  const cells = splitCells(text);
  const values = parsePastedValues(editor, draft, cells);
  if (values.length > 1 && isListValueStep(draft)) {
    return pasteListValues(editor, draft, values);
  }
  const isPlainText = values.length <= 1 && values[0] === cells[0];
  return isPlainText ? false : pasteJoinedValues(editor, values);
};

/**
 * Handles paste of newline/tab-separated values within a draft input. In a list of values each one
 * is added as an individual value; any other input gets them as comma-separated text.
 */
export const createDraftPaste = () =>
  Extension.create({
    name: "draftPaste",
    addProseMirrorPlugins() {
      const { editor } = this;
      return [
        new Plugin({
          props: { handlePaste: (_view, event) => handlePaste(editor, event) },
        }),
      ];
    },
  });
