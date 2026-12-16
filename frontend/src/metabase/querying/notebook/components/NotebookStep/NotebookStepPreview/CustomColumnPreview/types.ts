import type * as Lib from "metabase-lib";
import type { RawSeries } from "metabase-types/api";

/**
 * A query whose result shows the input columns, then the calculated columns after a
 * divider. Its result columns that are not listed don't show.
 */
export type ColumnPreviewSpec = {
  query: Lib.Query;
  stageIndex: number;
  inputColumns: Lib.ColumnMetadata[];
  calculatedColumns: Lib.ColumnMetadata[];
};

export type PreviewResult =
  | { type: "empty" }
  | { type: "table"; series: RawSeries; calculatedStart: number };

export type LoadedContent =
  | PreviewResult
  | { type: "error"; message: string; isRetryable: boolean };

export type PreviewContent =
  | LoadedContent
  | { type: "loading"; lastResult: PreviewResult | null }
  | { type: "stale"; lastResult: PreviewResult | null };
