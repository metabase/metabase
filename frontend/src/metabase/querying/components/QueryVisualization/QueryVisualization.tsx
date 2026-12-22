/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import { type ReactNode, useEffect, useState } from "react";
import { c, t } from "ttag";

import EmptyCodeResult from "assets/img/empty-states/code.svg";
import { Warnings } from "metabase/common/components/Warnings";
import QueryBuilderS from "metabase/css/query_builder.module.css";
import { Box, Flex, Stack, Text } from "metabase/ui";
import { isMac } from "metabase/utils/browser";
import { SERVER_ERROR_TYPES } from "metabase/utils/errors";
import { getGoalWarningMessage } from "metabase/visualizations/components/GoalWarning";
import { VisualizationRunningState } from "metabase/visualizations/components/Visualization/VisualizationRunningState";
import {
  getGraphGoalSettingsSection,
  prefetchVisualizationComponent,
} from "metabase/viz-core";
import * as Lib from "metabase-lib";
import { HARD_ROW_LIMIT } from "metabase-lib/v1/queries/utils";

import S from "./QueryVisualization.module.css";
import { RunButtonWithTooltip } from "./RunButtonWithTooltip";
import { VisualizationError } from "./VisualizationError";
import { VisualizationResult } from "./VisualizationResult";
import type { QueryVisualizationProps } from "./types";

export function QueryVisualization(props: QueryVisualizationProps) {
  const {
    className,
    question,
    isRunnable,
    isRunning,
    isObjectDetail,
    isResultDirty,
    isNativeEditorOpen,
    isDirtyStateShownForError,
    result,
    errorAction,
    emptyStateMessage,
    maxTableRows = HARD_ROW_LIMIT,
    onOpenChartSettings,
  } = props;

  const canRun = Lib.canRun(question.query(), question.type());
  const [warnings, setWarnings] = useState<string[]>([]);
  const [hasGoalWarning, setHasGoalWarning] = useState(false);
  const isGoalWarningShown = hasGoalWarning && onOpenChartSettings != null;

  function handleGoalWarningClick() {
    onOpenChartSettings?.({
      initialChartSettings: { section: getGraphGoalSettingsSection() },
    });
  }

  // The result is not rendered until the query returns, so the chart chunk
  // would only start downloading then. Start it from the display alone, so it
  // loads in parallel with the query.
  const display = question.display();
  useEffect(() => {
    prefetchVisualizationComponent(display);
  }, [display]);
  const isDirtyStateShown =
    canRun &&
    isResultDirty &&
    isRunnable &&
    !isRunning &&
    !isNativeEditorOpen &&
    (result?.error == null ||
      isDirtyStateShownForError ||
      result?.error_type === SERVER_ERROR_TYPES.missingRequiredParameter);

  return (
    <Box pos="relative" h="100%" className={cx(className, S.root)}>
      {isRunning ? <VisualizationRunningState className={S.overlay} /> : null}
      <VisualizationDirtyState
        {...props}
        hidden={!isDirtyStateShown}
        className={S.overlay}
      />
      {!isObjectDetail && (
        <Warnings
          className={S.warnings}
          severity={isGoalWarningShown ? "error" : "warning"}
          size={18}
          warnings={
            isGoalWarningShown
              ? [getGoalWarningMessage("goal"), ...warnings]
              : warnings
          }
          onClick={isGoalWarningShown ? handleGoalWarningClick : undefined}
        />
      )}
      <Box
        className={cx(S.visualization, QueryBuilderS.Visualization, {
          [QueryBuilderS.VisualizationLoading]: isRunning,
        })}
        data-testid="query-visualization-root"
      >
        {result?.error ? (
          <VisualizationError
            className={S.spread}
            error={result.error}
            errorType={result.error_type}
            question={question}
            duration={result.duration ?? 0}
            errorAction={errorAction}
          />
        ) : result?.data ? (
          <VisualizationResult
            {...props}
            maxTableRows={maxTableRows}
            className={S.spread}
            onUpdateWarnings={setWarnings}
            onUpdateGoalWarning={setHasGoalWarning}
          />
        ) : !isRunning && !isDirtyStateShown ? (
          <VisualizationEmptyState message={emptyStateMessage} />
        ) : null}
      </Box>
    </Box>
  );
}

const VisualizationEmptyState = ({ message }: { message?: ReactNode }) => {
  const keyboardShortcut = getRunQueryShortcut();

  return (
    <Flex w="100%" h="100%" align="center" justify="center">
      <Stack maw="25rem" gap={0} ta="center" align="center">
        <Box maw="3rem" mb="0.75rem">
          <img src={EmptyCodeResult} alt="Code prompt icon" />
        </Box>
        {message === undefined && (
          <Text c="text-secondary">
            {c("{0} refers to the keyboard shortcut")
              .jt`To run your code, click on the Run button or type ${(
              <b key="shortcut">({keyboardShortcut})</b>
            )}`}
          </Text>
        )}
        <Text c="text-secondary">
          {message ?? t`Here's where your results will appear`}
        </Text>
      </Stack>
    </Flex>
  );
};

type VisualizationDirtyStateProps = {
  className?: string;
  isRunning?: boolean;
  isResultDirty?: boolean;
  runQuestionQuery?: () => void;
  cancelQuery?: () => void;
  hidden?: boolean;
};

export const VisualizationDirtyState = ({
  className,
  isRunning,
  isResultDirty,
  runQuestionQuery,
  cancelQuery,
  hidden,
}: VisualizationDirtyStateProps) => {
  const handleClick = () => {
    if (!hidden) {
      if (isRunning) {
        cancelQuery?.();
      } else {
        runQuestionQuery?.();
      }
    }
  };

  return (
    <Flex
      className={cx(className, QueryBuilderS.Overlay, {
        [QueryBuilderS.OverlayActive]: !hidden,
        [QueryBuilderS.OverlayHidden]: hidden,
      })}
      direction="column"
      justify="center"
      align="center"
      gap="sm"
      data-testid="run-button-overlay"
      onClick={handleClick}
    >
      <RunButtonWithTooltip
        className={S.shadowed}
        iconSize={32}
        circular
        hidden={hidden}
        isRunning={Boolean(isRunning)}
        isDirty={Boolean(isResultDirty)}
        getTooltip={getRunQueryShortcut}
      />
    </Flex>
  );
};

function getRunQueryShortcut() {
  return isMac() ? t`⌘ + return` : t`Ctrl + enter`;
}
