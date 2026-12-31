import type { Editor } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";

import { isLockedPill } from "../document";
import { getEditedPill, getPillToken } from "../nodes/nodes";
import { type PillNode, isPillNode } from "../nodes/types";

import { editPill } from "./actions";
import { placeDraftInput } from "./layout";
import { findDraftAt, getInputs, readDraft } from "./read";
import { isDraftStep } from "./types";

const getClickedStep = ({ target }: MouseEvent) => {
  const part =
    target instanceof Element
      ? target.closest("[data-part]")?.getAttribute("data-part")
      : null;
  return isDraftStep(part) ? part : null;
};

const getClickedFieldIndex = ({ target }: MouseEvent) => {
  const value =
    target instanceof Element ? target.closest("[data-part=value]") : null;
  const root = value?.closest("[data-node-view-wrapper]");
  if (!value || !root) {
    return null;
  }
  return [...root.querySelectorAll("[data-part=value]")].indexOf(value);
};

const editClickedPill = (
  editor: Editor,
  pill: PillNode,
  pos: number,
  event: MouseEvent,
) => {
  const step = getClickedStep(event);
  const token = getPillToken(pill);
  const hasParts = token?.content.type === "parts";
  if (hasParts && step === null) {
    return false;
  }
  if (step === "column" && isLockedPill(editor, token, pos)) {
    return false;
  }
  return editPill(editor, pos, step);
};

const editClickedPart = (editor: Editor, part: PmNode, pos: number) => {
  const step = part.type.name;
  const draft = findDraftAt(editor.state.doc.resolve(pos));
  if (!isDraftStep(step) || !draft) {
    return false;
  }
  if (
    step === "column" &&
    isLockedPill(editor, getEditedPill(draft.node), draft.pos)
  ) {
    return false;
  }
  return placeDraftInput(editor, draft, readDraft(draft), step);
};

const placeCaretInClickedField = (editor: Editor, event: MouseEvent) => {
  const index = getClickedFieldIndex(event);
  const draft = findDraftAt(editor.state.selection.$from);
  const input = draft && index !== null ? getInputs(draft)[index] : undefined;
  return input ? editor.commands.setTextSelection(input.to) : false;
};

/** Edits the clicked pill or draft part, or selects a pill it can't edit. */
export const handleNodeClick = (
  editor: Editor,
  node: PmNode,
  pos: number,
  event: MouseEvent,
) => {
  const isEdited = isPillNode(node)
    ? editClickedPill(editor, node, pos, event)
    : editClickedPart(editor, node, pos);
  if (isEdited) {
    placeCaretInClickedField(editor, event);
  } else if (isPillNode(node)) {
    editor.commands.setNodeSelection(pos);
  }
  editor.view.focus();
};
