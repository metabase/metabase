import { useMemo } from "react";
import { t } from "ttag";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { PreviewContentView } from "./PreviewContentView";
import {
  PreviewBox,
  PreviewRunView,
  getStatusText,
  useHasBeenCurrent,
} from "./PreviewRunView";
import { getLoadedContent } from "./preview-content";
import type { ColumnPreviewSpec, PreviewContent } from "./types";

type CustomColumnPreviewProps = {
  labelId: string;
  preview: ColumnPreviewSpec;
  question: Question;
  isStale: boolean;
  onRefresh: () => void;
};

/**
 * Unlike VisualizationPreview, which shows the step's rows as a table question, this shows
 * only the input columns of the preview, such as the inputs of the custom columns or the
 * groupings and inner aggregations of a summary, then its calculated columns after a
 * divider, with its own loading, empty and error states.
 */
export function CustomColumnPreview({
  labelId,
  preview,
  question,
  isStale,
  onRefresh,
}: CustomColumnPreviewProps) {
  const jsQuery = useMemo(() => Lib.toJsQuery(preview.query), [preview.query]);
  const hasBeenCurrent = useHasBeenCurrent(isStale);
  const { currentData, error, isFetching, refetch } = useGetAdhocQueryQuery(
    hasBeenCurrent ? jsQuery : skipToken,
  );
  const loadedContent = useMemo(
    () => getLoadedContent(preview, question, currentData ?? null, error),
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

export function CustomColumnPreviewLoader() {
  const content: PreviewContent = { type: "loading", lastResult: null };
  return (
    <PreviewBox status={getStatusText(content)}>
      <PreviewContentView content={content} />
    </PreviewBox>
  );
}

export function CustomColumnPreviewError() {
  return (
    <PreviewBox>
      <PreviewContentView
        content={{
          type: "error",
          message: t`Could not fetch preview`,
          isRetryable: false,
        }}
      />
    </PreviewBox>
  );
}
