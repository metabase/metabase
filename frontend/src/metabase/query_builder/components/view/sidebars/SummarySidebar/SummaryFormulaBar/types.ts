import type { FormulaBarOpenedEventDetail } from "metabase/querying/components/FormulaEditor";
import type * as Lib from "metabase-lib";

import type {
  SummaryDimensionWellId,
  SummaryQueryChangeOptions,
  SummaryWellId,
} from "../types";

export type SummaryFormulaClause = Lib.AggregationClause | Lib.ExpressionClause;

/** The formula of a chip in a `Summarize by` or `Group by` well. */
export type SummaryFormula = {
  /** Position among the stage's aggregations, or its custom columns. */
  index: number;
  /** Absent for an unnamed aggregation, which takes its name from the formula. */
  name?: string;
} & (
  | { wellId: "values"; clause: Lib.AggregationClause }
  | {
      wellId: SummaryDimensionWellId;
      /** The custom column of one or more groupings. */
      clause: Lib.ExpressionClause;
    }
);

export type SummaryFormulaBarOptions = {
  query: Lib.Query;
  stageIndex: number;
  isPivotMode: boolean;
  onAdd: (query: Lib.Query, wellId: SummaryWellId) => void;
  onEdit: (query: Lib.Query, options: SummaryQueryChangeOptions) => void;
};

/** The formula an edit starts from. Its text and name are known once it has loaded. */
export type SummaryFormulaOriginal =
  | { status: "loading" }
  | { status: "failed" }
  | { status: "ready"; source: string; hasCustomName: boolean };

export type SummaryFormulaDraft = {
  key: number;
  wellId: SummaryWellId;
  source: string;
} & (
  | { kind: "new"; name?: string }
  | {
      kind: "edit";
      clause: SummaryFormulaClause;
      original: SummaryFormulaOriginal;
    }
);

export type SummaryFormulaStartTrigger = Extract<
  FormulaBarOpenedEventDetail,
  "equals_sign" | "formula_option" | "generated_formula"
>;

export type SummaryFormulaEditTrigger = Extract<
  FormulaBarOpenedEventDetail,
  "chip_edit" | "column_header"
>;

export type SummaryFormulaInput = {
  start: (
    source: string,
    input: HTMLInputElement,
    trigger: SummaryFormulaStartTrigger,
    onReady: () => void,
    name?: string,
  ) => void;
  isPending: () => boolean;
  update: (source: string) => void;
  edit: (
    clause: SummaryFormulaClause,
    input: HTMLInputElement | null,
    trigger: SummaryFormulaEditTrigger,
  ) => void;
  /** Closes the bar if it shows this formula. Returns false, and stays open, if the formula has changes. */
  closeUnchanged: (clause: SummaryFormulaClause) => boolean;
};
