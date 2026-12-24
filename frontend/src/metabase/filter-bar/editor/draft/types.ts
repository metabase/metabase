import type { JSONContent } from "@tiptap/core";

import type { BoolOpToken } from "../../model";
import type {
  ColumnItem,
  FilterColumn,
  FilterOperator,
  FilterParts,
} from "../../types";
import type { DraftNode } from "../nodes/types";

export type DraftPos = { node: DraftNode; pos: number };

export type ExternalEditorRequest<F> = {
  editor: string;
  /** The filter of the edited pill at `pos`; none for a new filter */
  filter?: F;
  column?: FilterColumn;
  pos: number;
  targetTree: number;
  isFromColumnList?: boolean;
};

export type DraftStep = "column" | "operator" | "value";

const DRAFT_STEPS: readonly DraftStep[] = ["column", "operator", "value"];

export const isDraftStep = (value: unknown): value is DraftStep =>
  DRAFT_STEPS.some((step) => step === value);

export type ColumnPart = {
  type: "column";
  column: FilterColumn;
  targetTree: number;
};
export type OperatorPart = { type: "operator"; operator: FilterOperator };
export type ValuesPart = {
  type: "values";
  parts: FilterParts;
  targetTree: number;
};
export type DraftPart = ColumnPart | OperatorPart | ValuesPart;

export type DraftState = {
  step: DraftStep;
  /** Steps the draft can be placed at, in order */
  allowedSteps: readonly DraftStep[];
  edited: DraftPart | null;
  column: ColumnPart | null;
  operator: OperatorPart | null;
  valuesPart: ValuesPart | null;
  values: readonly unknown[];
  texts: string[];
  text: string;
};

export type CompleteParts = FilterParts & { targetTree: number };

export type DraftParts = Pick<DraftState, "column" | "operator"> & {
  values: readonly unknown[];
  valuesPart?: ValuesPart | null;
  inputIndex?: number;
};

export type DraftLayout = { content: JSONContent[]; caretIndex: number };

export type DraftPick<F> =
  | ColumnItem<F>
  | { type: "operator"; operator: FilterOperator }
  | { type: "boolOp"; boolOp: BoolOpToken["type"] };

export type ValuePickerInfo = {
  targetTree: number;
  parts: FilterParts;
  query: string;
  inputIndex: number;
};
