import cx from "classnames";
import {
  type ReactNode,
  type Ref,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { skipToken, useGetAdhocQueryQuery } from "metabase/api";
import visuallyHidden from "metabase/css/core/visually-hidden.module.css";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { PREVIEW_BOX_CLASS_NAME } from "../utils";

import S from "./CustomColumnPreview.module.css";
import { PreviewContentView } from "./PreviewContentView";
import { getContent, getLoadedContent } from "./preview-content";
import type { ColumnPreviewSpec, PreviewContent, PreviewResult } from "./types";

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
 *
 * The last result stays, dimmed, while the preview is stale or loading. A stale preview
 * keeps its request, so the same query can use it again, but its response doesn't show.
 */
export function CustomColumnPreview({
  labelId,
  preview,
  question,
  isStale,
  onRefresh,
}: CustomColumnPreviewProps) {
  const jsQuery = useMemo(() => Lib.toJsQuery(preview.query), [preview.query]);
  // a preview that opens stale runs the draft first, so it doesn't load the applied
  // formula; once current, it keeps its request while stale, so the same query reuses it
  const [hasBeenCurrent, setHasBeenCurrent] = useState(!isStale);
  if (!isStale && !hasBeenCurrent) {
    setHasBeenCurrent(true);
  }
  const { currentData, error, isFetching, refetch } = useGetAdhocQueryQuery(
    hasBeenCurrent ? jsQuery : skipToken,
  );
  const loadedContent = useMemo(
    () => getLoadedContent(preview, question, currentData ?? null, error),
    [preview, question, currentData, error],
  );

  const [lastResult, setLastResult] = useState<PreviewResult | null>(null);
  // the grid measures its columns only when it mounts, so each new result remounts it
  const [resultKey, setResultKey] = useState(0);
  const isNewResult =
    !isStale &&
    loadedContent !== null &&
    loadedContent.type !== "error" &&
    loadedContent !== lastResult;
  if (isNewResult) {
    setLastResult(loadedContent);
    setResultKey(resultKey + 1);
  }

  const content = getContent({
    isStale,
    isFetching,
    loadedContent,
    lastResult,
  });
  const isBusy = content.type === "loading" || content.type === "stale";
  const boxRef = useRef<HTMLDivElement>(null);
  // the refresh and retry buttons go away when the rows load, which drops their focus
  const isFocusReturnPendingRef = useRef(false);
  const withFocusReturn = (action: () => void) => () => {
    isFocusReturnPendingRef.current =
      boxRef.current?.contains(document.activeElement) ?? false;
    action();
  };
  useEffect(() => {
    if (isBusy || !isFocusReturnPendingRef.current) {
      return;
    }
    isFocusReturnPendingRef.current = false;
    if (document.activeElement === document.body) {
      boxRef.current?.focus();
    }
  }, [content.type, isBusy]);

  return (
    <PreviewBox ref={boxRef} status={getStatusText(content)}>
      <PreviewContentView
        key={resultKey}
        content={content}
        labelId={labelId}
        onRefresh={withFocusReturn(onRefresh)}
        onRetry={withFocusReturn(refetch)}
      />
    </PreviewBox>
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

type PreviewBoxProps = {
  ref?: Ref<HTMLDivElement>;
  status?: string;
  children: ReactNode;
};

function PreviewBox({ ref, status, children }: PreviewBoxProps) {
  return (
    <Flex
      ref={ref}
      className={cx(S.root, PREVIEW_BOX_CLASS_NAME)}
      direction="column"
      tabIndex={-1}
      data-testid="custom-column-preview"
    >
      <Box
        component="span"
        role="status"
        className={visuallyHidden.visuallyHidden}
      >
        {status}
      </Box>
      {children}
    </Flex>
  );
}

function getStatusText(content: PreviewContent): string {
  switch (content.type) {
    case "stale":
      return t`The preview is out of date`;
    case "loading":
      return t`Loading…`;
    case "error":
    case "empty":
    case "table":
      return "";
  }
}
