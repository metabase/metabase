import { useMemo } from "react";

import { skipToken, useGetAdhocQueriesQuery } from "metabase/api";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { PreviewRunView, useHasBeenCurrent } from "./PreviewRunView";
import { getFilterLoadedContent } from "./preview-content";
import type { FilterPreviewSpec } from "./types";

type FilterPreviewProps = {
  labelId: string;
  preview: FilterPreviewSpec;
  question: Question;
  isStale: boolean;
  onRefresh: () => void;
};

/**
 * Shows matching rows, then excluded rows, with each filter as Matches or Excluded. Both
 * requests of a run share one cache entry, so a run never shows rows of another run.
 */
export function FilterPreview({
  labelId,
  preview,
  question,
  isStale,
  onRefresh,
}: FilterPreviewProps) {
  const jsQueries = useMemo(
    () => [Lib.toJsQuery(preview.query), Lib.toJsQuery(preview.excludedQuery)],
    [preview.query, preview.excludedQuery],
  );
  const hasBeenCurrent = useHasBeenCurrent(isStale);
  const { currentData, error, isFetching, refetch } = useGetAdhocQueriesQuery(
    hasBeenCurrent ? jsQueries : skipToken,
  );
  const loadedContent = useMemo(
    () => getFilterLoadedContent(preview, question, currentData ?? null, error),
    [preview, question, currentData, error],
  );

  return (
    <PreviewRunView
      labelId={labelId}
      isStale={isStale}
      isFetching={isFetching}
      loadedContent={loadedContent}
      onRefresh={onRefresh}
      onRetry={refetch}
    />
  );
}
