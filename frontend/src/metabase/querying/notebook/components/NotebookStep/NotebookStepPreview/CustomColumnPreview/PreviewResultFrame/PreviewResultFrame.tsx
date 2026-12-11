import cx from "classnames";
import { t } from "ttag";

import { Box, Center, Text } from "metabase/ui";

import { PreviewRefreshButton } from "../PreviewRefreshButton";
import { PreviewTable } from "../PreviewTable";
import type { PreviewResult } from "../types";

import S from "./PreviewResultFrame.module.css";

export type PreviewResultState = "current" | "stale" | "loading";

type PreviewResultFrameProps = {
  result: PreviewResult | null;
  state: PreviewResultState;
  onRefresh?: () => void;
};

/**
 * Shows a result in every state at the same place in the tree, so that the table keeps its
 * scroll position when it becomes out of date. An out-of-date result is dimmed and inert,
 * under a button that refreshes it.
 */
export function PreviewResultFrame({
  result,
  state,
  onRefresh,
}: PreviewResultFrameProps) {
  const isOutdated = state !== "current";
  return (
    <Box
      className={cx(S.root, { [S.empty]: result === null })}
      aria-busy={state === "loading"}
      data-testid={isOutdated ? "custom-column-preview-outdated" : undefined}
    >
      {result !== null && (
        <Box className={cx({ [S.dimmed]: isOutdated })}>
          <PreviewResultView result={result} isInert={isOutdated} />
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
  isInert,
}: {
  result: PreviewResult;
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
    <PreviewTable
      series={result.series}
      calculatedStart={result.calculatedStart}
      isInert={isInert}
    />
  );
}
