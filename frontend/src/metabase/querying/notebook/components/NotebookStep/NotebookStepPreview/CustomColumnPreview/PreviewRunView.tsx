import cx from "classnames";
import { type ReactNode, type Ref, useEffect, useRef, useState } from "react";
import { t } from "ttag";

import visuallyHidden from "metabase/css/core/visually-hidden.module.css";
import { Box, Flex } from "metabase/ui";

import { PREVIEW_BOX_CLASS_NAME } from "../utils";

import S from "./CustomColumnPreview.module.css";
import { PreviewContentView } from "./PreviewContentView";
import { getContent } from "./preview-content";
import type { LoadedContent, PreviewContent, PreviewResult } from "./types";

/**
 * A preview that opens stale runs the draft first, so it doesn't load the applied formula.
 * Once current, it keeps its request while stale, so the same query reuses it.
 */
export function useHasBeenCurrent(isStale: boolean) {
  const [hasBeenCurrent, setHasBeenCurrent] = useState(!isStale);
  if (!isStale && !hasBeenCurrent) {
    setHasBeenCurrent(true);
  }
  return hasBeenCurrent;
}

type PreviewRunViewProps = {
  labelId: string;
  isStale: boolean;
  isFetching: boolean;
  loadedContent: LoadedContent | null;
  onRefresh: () => void;
  onRetry: () => void;
};

/**
 * The last result stays, dimmed, while the preview is stale or loading. A stale preview
 * keeps its request, so the same query can use it again, but its response doesn't show.
 */
export function PreviewRunView({
  labelId,
  isStale,
  isFetching,
  loadedContent,
  onRefresh,
  onRetry,
}: PreviewRunViewProps) {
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
        onRetry={withFocusReturn(onRetry)}
      />
    </PreviewBox>
  );
}

type PreviewBoxProps = {
  ref?: Ref<HTMLDivElement>;
  status?: string;
  children: ReactNode;
};

export function PreviewBox({ ref, status, children }: PreviewBoxProps) {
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

export function getStatusText(content: PreviewContent): string {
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
