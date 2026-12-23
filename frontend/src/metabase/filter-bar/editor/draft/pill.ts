import type { Editor } from "@tiptap/core";
import { match } from "ts-pattern";

import { type PillToken, pillToken } from "../../model";
import { type FilterParts, isPartsPillContent } from "../../types";
import { getContext } from "../context";
import { getEditedPill } from "../nodes/nodes";

import type { CompleteParts, DraftPos } from "./types";

export const toPillToken = <F>(
  editor: Editor,
  filter: F,
  targetTree: number,
) => {
  const treeAdapter = getContext<F>(editor).getAdapter().tree(targetTree);
  return pillToken(filter, treeAdapter.toPill(filter));
};

/** The filter of complete parts, or null when their values aren't valid */
const getDraftFilter = <F>(editor: Editor, parts: CompleteParts): F | null => {
  const { column, targetTree, operator, values } = parts;
  const hasValues = match(operator.valueKind)
    .with("none", () => true)
    .with(
      "range",
      () => values.length === 2 && values.every((value) => value !== ""),
    )
    .otherwise(() => values.length > 0);
  const treeAdapter = getContext<F>(editor).getAdapter().tree(targetTree);
  return hasValues ? treeAdapter.toFilter({ column, operator, values }) : null;
};

// values typed in the Bar are read back as text, so 10 and "10" are the same value
// opaque (object) values must be identical
const isSameValue = (value: unknown, other: unknown) =>
  value === other ||
  (typeof value !== "object" &&
    typeof other !== "object" &&
    String(value) === String(other));

const isSameParts = (parts: FilterParts, other: FilterParts) =>
  parts.column === other.column &&
  parts.operator.operator === other.operator.operator &&
  parts.values.length === other.values.length &&
  parts.values.every((value, index) => isSameValue(value, other.values[index]));

/**
 * The pill a draft will turn into if committed with `parts`.
 * null if `parts` don't create a valid filter.
 * The old pill is returned if requivalent to the edited one.
 */
export const getDraftPill = <F>(
  editor: Editor,
  draft: DraftPos,
  parts: CompleteParts,
): PillToken<F> | null => {
  const editedPill = getEditedPill<F>(draft.node);
  const isUnchanged =
    editedPill !== null &&
    isPartsPillContent(editedPill.content) &&
    isSameParts(parts, editedPill.content.parts);
  if (isUnchanged) {
    return editedPill;
  }
  const filter = getDraftFilter<F>(editor, parts);
  return filter === null ? null : toPillToken(editor, filter, parts.targetTree);
};
