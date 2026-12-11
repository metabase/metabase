import { t } from "ttag";

import { Flex, Loader, Text } from "metabase/ui";
import type { RawSeries } from "metabase-types/api";

import { OutdatedPreview } from "./OutdatedPreview";
import { PreviewRefreshButton } from "./PreviewRefreshButton";
import { PreviewTable } from "./PreviewTable";

export type PreviewResult =
  | { type: "empty" }
  | { type: "table"; series: RawSeries; calculatedStart: number };

export type LoadedContent = PreviewResult | { type: "error"; message: string };

export type PreviewContent =
  | LoadedContent
  | { type: "loading"; lastResult: PreviewResult | null }
  | { type: "stale"; lastResult: PreviewResult | null };

type PreviewContentViewProps = {
  content: PreviewContent;
  onRefresh?: () => void;
  onRetry?: () => void;
};

export function PreviewContentView({
  content,
  onRefresh,
  onRetry,
}: PreviewContentViewProps) {
  switch (content.type) {
    case "loading":
      if (content.lastResult === null) {
        return (
          <Flex align="center" justify="center" p="xl">
            <Loader size="xl" />
          </Flex>
        );
      }
      return (
        <OutdatedPreview isLoading>
          <PreviewResultView result={content.lastResult} />
        </OutdatedPreview>
      );
    case "stale":
      return (
        <OutdatedPreview onRefresh={onRefresh}>
          {content.lastResult !== null ? (
            <PreviewResultView result={content.lastResult} />
          ) : null}
        </OutdatedPreview>
      );
    case "error":
      return (
        <Flex align="center" justify="space-between" gap="md" px="md" py="sm">
          <Text c="feedback-negative" fz="sm">
            {content.message}
          </Text>
          {onRetry !== undefined && <PreviewRefreshButton onClick={onRetry} />}
        </Flex>
      );
    case "empty":
    case "table":
      return <PreviewResultView result={content} />;
  }
}

function PreviewResultView({ result }: { result: PreviewResult }) {
  if (result.type === "empty") {
    return (
      <Text c="text-secondary" fz="sm" px="md" py="sm">
        {t`No results`}
      </Text>
    );
  }
  return (
    <PreviewTable
      series={result.series}
      calculatedStart={result.calculatedStart}
    />
  );
}
