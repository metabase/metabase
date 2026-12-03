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

export type ExternalEditorRequest<F> = (
  | { type: "edit"; filter: F; pos: number }
  | { type: "new"; column: FilterColumn | null; pos: number }
) & { targetStage: number };

export type DraftStep = "column" | "operator" | "value";

export type ColumnPart = {
  type: "column";
  column: FilterColumn;
  targetStage: number;
};
export type OperatorPart = { type: "operator"; operator: FilterOperator };
export type ValuesPart = {
  type: "values";
  parts: FilterParts;
  targetStage: number;
};
export type DraftPart = ColumnPart | OperatorPart | ValuesPart;

export type DraftState = {
  step: DraftStep;
  edited: DraftPart | null;
  column: ColumnPart | null;
  operator: OperatorPart | null;
  valuesPart: ValuesPart | null;
  values: readonly unknown[];
  texts: string[];
  text: string;
};

export type DraftParts = Pick<DraftState, "column" | "operator"> & {
  values: readonly unknown[];
  valuesPart?: ValuesPart | null;
};

export type DraftLayout = { content: JSONContent[]; caretIndex: number };

export type DraftPick<F> =
  | ColumnItem<F>
  | { type: "operator"; operator: FilterOperator }
  | { type: "boolOp"; boolOp: BoolOpToken["type"] };
