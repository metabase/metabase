import {
  type Editor,
  type Range,
  findChildren,
  findParentNodeClosestToPos,
} from "@tiptap/core";
import type { Node as PmNode, ResolvedPos } from "@tiptap/pm/model";
import type { Selection } from "@tiptap/pm/state";
import { match } from "ts-pattern";

import { getDraftPart, getEditedPill } from "../nodes/nodes";
import {
  type DraftNode,
  isColumnNode,
  isDraftInputNode,
  isDraftNode,
  isOperatorNode,
  isValueNode,
} from "../nodes/types";

import { parseValues } from "./parse-values";
import type {
  CompleteParts,
  DraftPart,
  DraftParts,
  DraftPos,
  DraftState,
  DraftStep,
} from "./types";

const asColumnPart = (part: DraftPart | null) =>
  part?.type === "column" ? part : null;

const asOperatorPart = (part: DraftPart | null) =>
  part?.type === "operator" ? part : null;

const asValuesPart = (part: DraftPart | null) =>
  part?.type === "values" ? part : null;

export const findDraftAt = ($pos: ResolvedPos): DraftPos | undefined => {
  const found = findParentNodeClosestToPos($pos, isDraftNode);
  return found && isDraftNode(found.node)
    ? { node: found.node, pos: found.pos }
    : undefined;
};

/**
 * The top-level text ending at `$pos`. Only composing with an IME outside
 * a draft leaves such text, until it's wrapped in a draft.
 */
export const findLooseTextAt = ({
  depth,
  pos,
  nodeBefore,
}: ResolvedPos): Range | null =>
  depth === 0 && nodeBefore?.isText
    ? { from: pos - nodeBefore.nodeSize, to: pos }
    : null;

/** Whether the whole selection is within one draft input */
export const isInDraftInput = ({ $from, $to }: Selection) =>
  isDraftInputNode($from.parent) && $from.sameParent($to);

export const findDraftStartingAt = (doc: PmNode, pos: number) => {
  const node = doc.nodeAt(pos);
  return isDraftNode(node) ? { node, pos } : null;
};

export const getInputs = (draft: DraftPos) =>
  findChildren(draft.node, isDraftInputNode).map(({ node, pos }) => {
    const from = draft.pos + 2 + pos;
    return { node, from, to: from + node.content.size };
  });

export const getInputRange = (draft: DraftPos) => {
  const [input] = getInputs(draft);
  return input ?? { from: draft.pos + 1, to: draft.pos + 1 };
};

export const hasParts = (draft: DraftNode) => draft.childCount > 1;

// A draft with only the input of an edited part isn't empty: e.g. the column
// of a new filter, edited after ← from the operator
export const isEmptyDraft = (draft: DraftNode) =>
  !hasParts(draft) &&
  draft.textContent === "" &&
  getDraftPart(draft.child(0)) === null;

/** Should draft be presented as plain text? */
export const isTextDraft = (draft: DraftNode) =>
  !hasParts(draft) &&
  getDraftPart(draft.child(0)) === null &&
  getEditedPill(draft) === null;

const getAllowedSteps = ({
  column,
  operator,
}: Pick<DraftParts, "column" | "operator">): readonly DraftStep[] => {
  if (!column) {
    return ["column"];
  }
  if (!operator || operator.operator.valueKind === "none") {
    return ["column", "operator"];
  }
  return ["column", "operator", "value"];
};

export const getDefaultStep = (
  parts: Pick<DraftParts, "column" | "operator">,
) => getAllowedSteps(parts).at(-1) ?? "column";

const getStep = (before: readonly PmNode[]): DraftStep => {
  if (before.some(isOperatorNode)) {
    return "value";
  }
  return before.some(isColumnNode) ? "operator" : "column";
};

const readPart = (
  node: PmNode | undefined,
  isEdited: boolean,
  edited: DraftPart | null,
) => {
  if (node) {
    return getDraftPart(node);
  }
  return isEdited ? edited : null;
};

export const readDraft = (draft: DraftPos): DraftState => {
  const { children } = draft.node;
  const inputIndex = children.findIndex(isDraftInputNode);
  const input = children[inputIndex];
  const step = getStep(inputIndex >= 0 ? children.slice(0, inputIndex) : []);
  const edited = input ? getDraftPart(input) : null;
  const column = children.find(isColumnNode);
  const operator = children.find(isOperatorNode);
  const values = children.find(isValueNode);
  const fields = {
    step,
    edited,
    column: asColumnPart(readPart(column, step === "column", edited)),
    operator: asOperatorPart(readPart(operator, step === "operator", edited)),
    valuesPart: asValuesPart(values ? getDraftPart(values) : null),
    texts: children.filter(isDraftInputNode).map((node) => node.textContent),
    text: draft.node.textContent,
  };
  return {
    ...fields,
    allowedSteps: getAllowedSteps(fields),
    values: fields.valuesPart
      ? fields.valuesPart.parts.values
      : getFieldValues(fields),
  };
};

const getFieldValues = (
  info: Pick<DraftState, "texts" | "operator" | "step">,
) => {
  const texts = info.texts.map((text) => text.trim());
  const isEmpty = texts.every((text) => text === "");
  if (info.step !== "value" || isEmpty) {
    return [];
  }
  return match(info.operator?.operator.valueKind)
    .with("single", () => texts.slice(0, 1))
    .with("range", () => texts.slice(0, 2))
    .otherwise(() => []);
};

/** The list values with the `added` ones that aren't in it yet */
export const addListValues = (
  values: readonly unknown[],
  added: readonly string[],
) => {
  const texts = new Set(values.map(String));
  return [...values, ...new Set(added.filter((value) => !texts.has(value)))];
};

/**
 * The column, operator and values of a draft at its last step, with the typed
 * text added to list values. Null before the last step.
 */
export const getCompleteParts = (draft: DraftState): CompleteParts | null => {
  const {
    column,
    operator: operatorPart,
    step,
    allowedSteps,
    text,
    values,
  } = draft;
  const isAtLastStep = step === allowedSteps.at(-1);
  if (!column || !operatorPart || !isAtLastStep) {
    return null;
  }
  const { operator } = operatorPart;
  return {
    column: column.column,
    targetTree: column.targetTree,
    operator,
    values:
      operator.valueKind === "multi"
        ? addListValues(values, parseValues(text))
        : values,
  };
};

export const getDraftRange = (draft: DraftPos) => ({
  from: draft.pos,
  to: draft.pos + draft.node.nodeSize,
});

export const findPartStep = ($position: ResolvedPos) => {
  const draft = findDraftAt($position);
  if (!draft) {
    return {
      range: { from: $position.pos, to: $position.pos },
      query: "",
      text: "",
    };
  }
  const { step, edited, text } = readDraft(draft);
  if (step === "value") {
    return null;
  }
  const to = edited ? getInputRange(draft).to + 1 : getDraftRange(draft).to;
  return { range: { from: draft.pos, to }, query: text, text };
};

export const getCaretInput = (editor: Editor) => {
  const { selection } = editor.state;
  const draft = findDraftAt(selection.$from);
  const inputs = draft ? getInputs(draft) : [];
  const index = inputs.findIndex(
    ({ from, to }) => selection.from >= from && selection.from <= to,
  );
  const input = inputs[index];
  if (!draft || !selection.empty || !input) {
    return null;
  }
  return {
    draft,
    inputs,
    index,
    isAtStart: selection.from === input.from,
    isAtEnd: selection.from === input.to,
    isFirst: index === 0,
    isLast: index === inputs.length - 1,
  };
};
