import { t } from "ttag";

import { Box, Center, Text } from "metabase/ui";

import { PreviewGrid } from "../PreviewGrid";
import { PreviewRefreshButton } from "../PreviewRefreshButton";
import type { PreviewResult } from "../types";

import S from "./PreviewResultFrame.module.css";

export type PreviewResultState = "current" | "stale" | "loading";

type PreviewResultFrameProps = {
  result: PreviewResult | null;
  state: PreviewResultState;
  labelId?: string;
  onRefresh?: () => void;
};

/**
 * Shows the current, stale and loading results at the same place in the tree, so that the
 * table keeps its scroll position when it becomes out of date. An out-of-date result is
 * dimmed and inert, under the Refresh button, which spins while the refresh loads.
 */
export function PreviewResultFrame({
  result,
  state,
  labelId,
  onRefresh,
}: PreviewResultFrameProps) {
  const isOutdated = state !== "current";
  return (
    <Box
      pos="relative"
      mih={result === null ? "5rem" : undefined}
      aria-busy={state === "loading"}
      data-testid={isOutdated ? "custom-column-preview-outdated" : undefined}
    >
      {result !== null && (
        <Box opacity={isOutdated ? 0.5 : undefined}>
          <PreviewResultView
            result={result}
            labelId={labelId}
            isInert={isOutdated}
          />
        </Box>
      )}
      {isOutdated && (
        <Center className={S.refreshLayer}>
          <PreviewRefreshButton
            className={S.refreshButton}
            isLoading={state === "loading"}
            onClick={onRefresh}
          />
        </Center>
      )}
    </Box>
  );
}

function PreviewResultView({
  result,
  labelId,
  isInert,
}: {
  result: PreviewResult;
  labelId?: string;
  isInert: boolean;
}) {
  if (result.type === "empty") {
    return (
      <Text c="text-secondary" fz="sm" px="md" py="sm">
        {t`No results`}
      </Text>
    );
  }
  return (
    <PreviewGrid
      series={result.series}
      calculatedStart={result.calculatedStart}
      filterOutcomes={result.filterOutcomes}
      labelId={labelId}
      isInert={isInert}
    />
  );
}
