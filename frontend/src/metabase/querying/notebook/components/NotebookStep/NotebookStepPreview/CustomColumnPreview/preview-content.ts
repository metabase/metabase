import { t } from "ttag";

import { extractRemappedColumns } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

import { getPreviewErrorMessage } from "../utils";

import {
  getColumnPreviewData,
  hasOneValuePerColumn,
} from "./column-preview-data";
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
  const isSummary = preview.type === "summary";
  // the extraction pairs values with columns by position, so it can hide a missing value
  // and fails on an extra one
  if (isSummary && !hasOneValuePerColumn(result.data.cols, result.data.rows)) {
    return getUnmappableResultError();
  }
  const resultData = isSummary
    ? extractRemappedColumns(result.data)
    : result.data;
  const data = getColumnPreviewData(preview, resultData.cols, resultData.rows);
  if (data === null) {
    return getUnmappableResultError();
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

function getUnmappableResultError(): LoadedContent {
  return {
    type: "error",
    message: t`Could not fetch preview`,
    isRetryable: false,
  };
}
