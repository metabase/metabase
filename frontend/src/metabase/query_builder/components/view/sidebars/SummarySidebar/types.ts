import type * as Lib from "metabase-lib";
import type {
  ColumnNameColumnSplitSetting,
  IconName,
} from "metabase-types/api";

import type { SummaryFormulaRename } from "../../../../utils/summary-formulas";

/** `values` is Summarize by, `columns` is Group by, `rows` is the Rows well of pivot mode. */
export type SummaryWellId = "values" | "columns" | "rows";

export type SummaryDimensionWellId = Exclude<SummaryWellId, "values">;

/** What a change of the wells does to the pivot table of the question. */
export type SummaryPivotChange =
  | { type: "show"; columnSplit: ColumnNameColumnSplitSetting }
  | { type: "hide" };

export type SummaryQueryChangeOptions = {
  isFormulaCreated?: boolean;
  renamedFormula?: SummaryFormulaRename;
  /** A formula of the stage changed its definition. */
  editedFormula?: boolean;
  /** The change kept each result column in its position. */
  isInPlaceColumnChange?: boolean;
};

export type SummaryField =
  | { kind: "count" }
  | { kind: "column"; column: Lib.ColumnMetadata }
  | { kind: "metric"; metric: Lib.MetricMetadata }
  | { kind: "measure"; measure: Lib.MeasureMetadata };

export type SummaryFieldItem = {
  key: string;
  name: string;
  icon: IconName;
  field: SummaryField;
};

export type SummaryFieldSection = {
  key: string;
  name: string;
  items: SummaryFieldItem[];
};

export type SummaryOperatorOption = {
  operator: Lib.AggregationOperator;
  shortName: string;
  displayName: string;
  isSelected: boolean;
};

export type SummaryValueItem = {
  clause: Lib.AggregationClause;
  key: string;
  label: string;
  isNamed: boolean;
} & (
  | { kind: "count" }
  | {
      kind: "column";
      column: Lib.ColumnMetadata;
      operatorOptions: SummaryOperatorOption[];
    }
  | { kind: "metric" }
  | { kind: "measure" }
  | { kind: "expression" }
);

export type SummaryBucketOption = {
  displayName: string;
  isSelected: boolean;
  column: Lib.ColumnMetadata;
};

export type SummaryDimensionItem = {
  clause: Lib.BreakoutClause;
  expression?: Lib.ExpressionClause;
  key: string;
  label: string;
  bucketOptions: SummaryBucketOption[];
  initialBucketOptionCount: number;
};

export type SummaryDragItem =
  | { kind: "field"; field: SummaryField; label: string }
  | { kind: "value"; item: SummaryValueItem }
  | {
      kind: "dimension";
      item: SummaryDimensionItem;
      wellId: SummaryDimensionWellId;
    };

export type BreakoutListItem = Lib.ColumnDisplayInfo & {
  column: Lib.ColumnMetadata;
  breakout?: Lib.BreakoutClause;
};
