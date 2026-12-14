import type { RawSeries } from "metabase-types/api";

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
