import cx from "classnames";
import { type ReactNode, useMemo, useState } from "react";
import { t } from "ttag";

import { useGetAdhocQueryQuery } from "metabase/api";
import { Flex } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

import { PREVIEW_BOX_CLASS_NAME, getPreviewErrorMessage } from "../utils";

import S from "./CustomColumnPreview.module.css";
import {
  type LoadedContent,
  type PreviewContent,
  PreviewContentView,
  type PreviewResult,
} from "./PreviewContentView";
import {
  type CustomColumnPreviewSpec,
  getCustomColumnPreviewData,
} from "./custom-column-preview";

type CustomColumnPreviewProps = {
  preview: CustomColumnPreviewSpec;
  question: Question;
  isStale: boolean;
  onRefresh: () => void;
};

/**
 * The last result stays, dimmed, while the preview is stale or loading. A stale preview
 * keeps its request, so the same query can use it again, but its response doesn't show.
 */
export function CustomColumnPreview({
  preview,
  question,
  isStale,
  onRefresh,
}: CustomColumnPreviewProps) {
  const jsQuery = useMemo(() => Lib.toJsQuery(preview.query), [preview.query]);
  const { currentData, error, isFetching, refetch } =
    useGetAdhocQueryQuery(jsQuery);
  const loadedContent = useMemo(
    () => getLoadedContent(preview, question, currentData ?? null, error),
    [preview, question, currentData, error],
  );

  const [lastResult, setLastResult] = useState<PreviewResult | null>(null);
  const isNewResult =
    !isStale &&
    loadedContent !== null &&
    loadedContent.type !== "error" &&
    loadedContent !== lastResult;
  if (isNewResult) {
    setLastResult(loadedContent);
  }

  const content = getContent(isStale, isFetching, loadedContent, lastResult);
  return (
    <PreviewBox>
      <PreviewContentView
        content={content}
        onRefresh={onRefresh}
        onRetry={refetch}
      />
    </PreviewBox>
  );
}

export function CustomColumnPreviewError() {
  return (
    <PreviewBox>
      <PreviewContentView
        content={{ type: "error", message: t`Could not fetch preview` }}
      />
    </PreviewBox>
  );
}

function PreviewBox({ children }: { children: ReactNode }) {
  return (
    <Flex
      className={cx(S.root, PREVIEW_BOX_CLASS_NAME)}
      direction="column"
      data-testid="custom-column-preview"
    >
      {children}
    </Flex>
  );
}

function getContent(
  isStale: boolean,
  isFetching: boolean,
  loadedContent: LoadedContent | null,
  lastResult: PreviewResult | null,
): PreviewContent {
  if (isStale) {
    return { type: "stale", lastResult };
  }
  if (isFetching || loadedContent === null) {
    return { type: "loading", lastResult };
  }
  return loadedContent;
}

/** Null until the query has a result. */
function getLoadedContent(
  preview: CustomColumnPreviewSpec,
  question: Question,
  result: Dataset | null,
  error: unknown,
): LoadedContent | null {
  const errorMessage = getPreviewErrorMessage(error, result);
  if (errorMessage !== null) {
    return { type: "error", message: errorMessage };
  }
  if (result === null) {
    return null;
  }
  const data = getCustomColumnPreviewData(
    preview,
    result.data.cols,
    result.data.rows,
  );
  if (data === null) {
    return { type: "error", message: t`Could not fetch preview` };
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
          ...result.data,
          cols,
          rows,
          results_metadata: { columns: cols },
        },
      },
    ],
    calculatedStart,
  };
}
