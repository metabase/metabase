import { Extension } from "@tiptap/core";
import { Plugin } from "@tiptap/pm/state";
import type { EditorView } from "@tiptap/pm/view";

import { isDraftInputNode } from "../../nodes/types";
import { encodeValue } from "../parse-values";

const LINE_BREAK = /\r\n?|\n/;

const isInDraftInput = ({ state: { selection } }: EditorView) =>
  isDraftInputNode(selection.$from.parent) &&
  selection.$from.sameParent(selection.$to);

const joinLines = (text: string) =>
  text
    .split(LINE_BREAK)
    .map((line) => line.trim())
    .filter((line) => line !== "")
    .map(encodeValue)
    .join(", ");

const handlePaste = (view: EditorView, event: ClipboardEvent) => {
  const text = event.clipboardData?.getData("text/plain") ?? "";
  if (!isInDraftInput(view) || !LINE_BREAK.test(text)) {
    return false;
  }
  const { from, to } = view.state.selection;
  view.dispatch(view.state.tr.insertText(joinLines(text), from, to));
  return true;
};

/**
 * Pasting lines into a draft input puts them in as comma-separated values,
 * e.g. a column copied from a spreadsheet.
 */
export const createDraftPaste = () =>
  Extension.create({
    name: "draftPaste",
    addProseMirrorPlugins: () => [new Plugin({ props: { handlePaste } })],
  });
