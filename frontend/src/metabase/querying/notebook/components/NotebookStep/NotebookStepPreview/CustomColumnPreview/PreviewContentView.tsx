import type { ReactElement } from "react";

import { Flex, Loader, Text } from "metabase/ui";

import { PreviewRefreshButton } from "./PreviewRefreshButton";
import { PreviewResultFrame } from "./PreviewResultFrame";
import type { PreviewContent } from "./types";

type PreviewContentViewProps = {
  content: PreviewContent;
  onRefresh?: () => void;
  onRetry?: () => void;
};

export function PreviewContentView({
  content,
  onRefresh,
  onRetry,
}: PreviewContentViewProps): ReactElement {
  switch (content.type) {
    case "loading":
      if (content.lastResult === null) {
        return (
          <Flex align="center" justify="center" p="xl">
            <Loader size="xl" />
          </Flex>
        );
      }
      return <PreviewResultFrame result={content.lastResult} state="loading" />;
    case "stale":
      return (
        <PreviewResultFrame
          result={content.lastResult}
          state="stale"
          onRefresh={onRefresh}
        />
      );
    case "error":
      return (
        <Flex align="center" justify="space-between" gap="md" px="md" py="sm">
          <Text c="feedback-negative" fz="sm" role="alert">
            {content.message}
          </Text>
          {content.isRetryable && onRetry !== undefined && (
            <PreviewRefreshButton onClick={onRetry} />
          )}
        </Flex>
      );
    case "empty":
    case "table":
      return <PreviewResultFrame result={content} state="current" />;
  }
}
