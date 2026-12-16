import type * as Lib from "metabase-lib";
import type { RawSeries } from "metabase-types/api";

/**
 * A query whose result shows the input columns, then the calculated columns after a
 * divider. Its result columns that are not listed don't show.
 *
 * A summary's inputs are its groupings, which identify its rows, and the aggregations
 * inside its summaries. Every listed column must be in the result, and groupings show
 * their remapped values.
 */
export type ColumnPreviewSpec = {
  type: "custom-column" | "summary";
  query: Lib.Query;
  stageIndex: number;
  inputColumns: Lib.ColumnMetadata[];
  calculatedColumns: Lib.ColumnMetadata[];
  columnTitles?: ReadonlyMap<Lib.ColumnMetadata, string>;
};

/**
 * Previews the filters of a stage as calculated columns: `query` returns the rows that the
 * filters keep, and `excludedQuery` the rows that they remove.
 */
export type FilterPreviewSpec = Omit<ColumnPreviewSpec, "type"> & {
  type: "filter";
  excludedQuery: Lib.Query;
};

export type StepPreviewSpec = ColumnPreviewSpec | FilterPreviewSpec;

/** The calculated columns show filter outcomes. */
export type FilterOutcomes = {
  inResultIndex: number | null;
};

export type PreviewResult =
  | { type: "empty" }
  | {
      type: "table";
      series: RawSeries;
      calculatedStart: number;
      filterOutcomes?: FilterOutcomes;
    };

export type LoadedContent =
  | PreviewResult
  | { type: "error"; message: string; isRetryable: boolean };

export type PreviewContent =
  | LoadedContent
  | { type: "loading"; lastResult: PreviewResult | null }
  | { type: "stale"; lastResult: PreviewResult | null };
