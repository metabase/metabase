import type { EditorView } from "@codemirror/view";

import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import type { FormulaBarTriggerLocation } from "./analytics";

export type StageExpression = {
  clause: Lib.ExpressionClause;
  index: number;
};

export type NamedExpression = {
  name: string;
  clause: Lib.ExpressionClause;
  /** The formula as typed in the editor. */
  source: string;
};

/** A custom column or an aggregation of a stage, by its position. */
export type FormulaPosition = {
  type: "expression" | "aggregation";
  index: number;
};

/** A custom column that has a new name. */
export type FormulaRename = {
  /** The stage of the custom column. A negative index counts from the last stage. */
  stageIndex: number;
  name: string;
  nextName: string;
};

export type FormulaSourceStatus = "loading" | "ready" | "failed";

export type FormulaEditorProps = {
  query: Lib.Query;
  stageIndex: number;
  database: Database | undefined;
  expressionMode: Lib.ExpressionMode;
  /** Position of the edited clause, so the formula cannot refer to itself. */
  expressionIndex?: number;
  initialSource?: string;
  initialName?: string;
  /** Represents the formula loading status in the editor */
  sourceStatus?: FormulaSourceStatus;
  submitLabel: string;
  triggerLocation: FormulaBarTriggerLocation;
  onEditorCreate?: (view: EditorView) => void;
  onNameChange?: (name: string, source: string) => void;
  onSubmit: (expression: NamedExpression) => void;
  onCancel: () => void;
};
