/*
 * PROTOTYPE: a copy of the summarize sidebar's logic from the prototype on the
 * "prototype-dashboard-summarize" branch (query_builder/components/view/
 * SummarySidebar). The card builder is built on this version, which differs
 * from the summarize sidebar on master.
 */
import type * as Lib from "metabase-lib";

export const SUMMARY_WELL_IDS = ["rows", "columns", "values"] as const;

export type SummaryWellId = (typeof SUMMARY_WELL_IDS)[number];

export type SummaryDimensionWellId = Exclude<SummaryWellId, "values">;

/** `aggregation` for Values, `expression` for the custom columns Rows and Columns group by. */
export type SummaryExpressionMode = "aggregation" | "expression";

/** A custom expression written in a well's formula input, with the name its result column gets. */
export type SummaryExpression = {
  name: string;
  clause: Lib.ExpressionClause;
};

/** A grouping: an existing column, or a custom column computed by an expression. */
export type SummaryDimension =
  | { id: string; column: Lib.ColumnMetadata }
  | { id: string; expression: SummaryExpression };

export type SummaryValue =
  | { id: string; type: "count" }
  | {
      id: string;
      type: "column";
      column: Lib.ColumnMetadata;
      operatorShortName: string;
    }
  | { id: string; type: "metric"; metric: Lib.MetricMetadata }
  // added in the visualizer prototype: the summarize sidebar copy had no measures
  | { id: string; type: "measure"; measure: Lib.MeasureMetadata }
  | { id: string; type: "expression"; expression: SummaryExpression };

export type SummaryDefinition = {
  rows: SummaryDimension[];
  columns: SummaryDimension[];
  values: SummaryValue[];
};

/** The query a summary is built on top of: the summarized question's query, minus raw-row presentation clauses. */
export type SummaryBase = {
  query: Lib.Query;
  stageIndex: number;
};

export type SummaryDragItem =
  | { kind: "column"; column: Lib.ColumnMetadata; label: string }
  | { kind: "metric"; metric: Lib.MetricMetadata; label: string }
  | { kind: "count"; label: string }
  | { kind: "chip"; wellId: SummaryWellId; itemId: string; label: string };
