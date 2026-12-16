import { t } from "ttag";

import { extractRemappedColumns } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

import { getPreviewErrorMessage } from "../utils";

import { getColumnPreviewData } from "./column-preview-data";
import type {
  ColumnPreviewSpec,
  LoadedContent,
  PreviewContent,
  PreviewResult,
} from "./types";

type GetContentOptions = {
  isStale: boolean;
  isFetching: boolean;
  loadedContent: LoadedContent | null;
  lastResult: PreviewResult | null;
};

export function getContent({
  isStale,
  isFetching,
  loadedContent,
  lastResult,
}: GetContentOptions): PreviewContent {
  if (isStale) {
    return { type: "stale", lastResult };
  }
  if (isFetching || loadedContent === null) {
    return { type: "loading", lastResult };
  }
  return loadedContent;
}

/** Null until the query has a result or an error. */
export function getLoadedContent(
  preview: ColumnPreviewSpec,
  question: Question,
  result: Dataset | null,
  error: unknown,
): LoadedContent | null {
  const errorMessage = getPreviewErrorMessage(error, result);
  if (errorMessage !== null) {
    return { type: "error", message: errorMessage, isRetryable: true };
  }
  if (result === null) {
    return null;
  }
  const resultData =
    preview.type === "summary"
      ? extractRemappedColumns(result.data)
      : result.data;
  const data = getColumnPreviewData(preview, resultData.cols, resultData.rows);
  if (data === null) {
    return {
      type: "error",
      message: t`Could not fetch preview`,
      isRetryable: false,
    };
  }
  if (data.rows.length === 0) {
    return { type: "empty" };
  }
  const { cols, rows, calculatedStart } = data;
  return {
    type: "table",
    series: [
      {
        card: question.card(),
        data: {
          ...resultData,
          cols,
          rows,
          results_metadata: { columns: cols },
        },
      },
    ],
    calculatedStart,
  };
}
