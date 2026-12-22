import cx from "classnames";
import { useMemo, useState } from "react";
import { c, t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import CS from "metabase/css/core/index.css";
import { HEADER_HEIGHT, ROW_HEIGHT } from "metabase/data-grid/constants";
import {
  type DraftQuestionBuilder,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { RequiredFilterEmptyState } from "metabase/querying/required-filter";
import { Box, Button, Flex, Icon, Paper } from "metabase/ui";
import { getScrollBarSize } from "metabase/utils/dom";
import { checkNotNull } from "metabase/utils/types";
import Visualization from "metabase/visualizations/components/Visualization";
import * as Lib from "metabase-lib";
import type { Dataset } from "metabase-types/api";

import type { NotebookStep } from "../../../types";
import {
  useEditedQuestionId,
  useRequiredFilterState,
} from "../../Notebook/context";

import S from "./NotebookStepPreview.module.css";
import type { QuestionResultLoaderChildrenProps } from "./QuestionResultLoader";
import { QuestionResultLoader } from "./QuestionResultLoader";

const PREVIEW_ROWS_LIMIT = 10;

const getPreviewQuestion = (
  step: NotebookStep,
  buildQuestion: DraftQuestionBuilder,
) => {
  const { stageIndex } = step;
  const previewQuery = checkNotNull(step.previewQuery);
  const limit = Lib.currentLimit(previewQuery, stageIndex);
  const hasSuitableLimit = limit !== null && limit <= PREVIEW_ROWS_LIMIT;
  const queryWithLimit = hasSuitableLimit
    ? previewQuery
    : Lib.limit(previewQuery, stageIndex, PREVIEW_ROWS_LIMIT);

  return buildQuestion({ dataset_query: Lib.toJsQuery(queryWithLimit) })
    .setDisplay("table")
    .setSettings({ "table.pivot": false });
};

function getPreviewViolationMessage(
  query: Lib.Query,
  violation: Lib.RequiredFilterViolation,
  hasQuestionViolation: boolean,
): string {
  const tableName = Lib.displayInfo(query, 0, violation.table).displayName;
  const fieldName = Lib.displayInfo(query, 0, violation.column).displayName;

  if (hasQuestionViolation) {
    return c("{0} is a table name and {1} is a column name")
      .t`Queries on ${tableName} need a filter on ${fieldName}. Add a filter on ${fieldName} to preview this step.`;
  }

  return c("{0} is a table name and {1} is a column name")
    .t`Queries on ${tableName} need a filter on ${fieldName}. Preview the Filter step or a later step instead.`;
}

type NotebookStepPreviewProps = {
  step: NotebookStep;
  onClose: () => void;
};

export const NotebookStepPreview = ({
  step,
  onClose,
}: NotebookStepPreviewProps) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const requiredFilter = useRequiredFilterState();
  const editedQuestionId = useEditedQuestionId();
  const previewQuestion = useMemo(
    () => getPreviewQuestion(step, buildQuestion),
    [step, buildQuestion],
  );
  const [activeQuestion, setActiveQuestion] = useState(previewQuestion);

  const refresh = () => {
    setActiveQuestion(previewQuestion);
  };

  const isDirty = useMemo(
    () => activeQuestion.isDirtyComparedTo(previewQuestion),
    [activeQuestion, previewQuestion],
  );

  const activeQuery = activeQuestion.query();
  // Earlier steps (such as Data, Join, or Custom column) truncate stage-0 filters from the preview query.
  // Pre-existing saved questions (`isEnforced === false`) stay exempt via `editedQuestionId`.
  const previewViolation = useMemo(
    () =>
      requiredFilter?.isEnforced
        ? Lib.requiredFilterViolation(activeQuery)
        : null,
    [requiredFilter?.isEnforced, activeQuery],
  );

  return (
    <Box pt="lg" data-testid="preview-root">
      <Flex justify="space-between" align="center" mb="sm">
        <span className={CS.textBold}>{t`Preview`}</span>
        <Flex align="flex-end">
          <Icon
            name="close"
            onClick={onClose}
            className={cx(
              CS.textSecondaryHoverPrimary,
              CS.cursorPointer,
              CS.ml1,
            )}
          />
        </Flex>
      </Flex>
      {isDirty && (
        <Flex
          align="center"
          justify="center"
          className={cx(
            CS.bordered,
            CS.shadowed,
            CS.rounded,
            CS.bgWhite,
            CS.p4,
          )}
        >
          <Button onClick={refresh}>{t`Refresh`}</Button>
        </Flex>
      )}
      {!isDirty && previewViolation != null && (
        <Paper
          withBorder
          shadow="sm"
          radius="sm"
          bg="background_surface-primary"
        >
          <RequiredFilterEmptyState
            query={activeQuery}
            violation={previewViolation}
            message={getPreviewViolationMessage(
              activeQuery,
              previewViolation,
              requiredFilter?.violation != null,
            )}
          />
        </Paper>
      )}
      {!isDirty && previewViolation == null && (
        <QuestionResultLoader
          question={activeQuestion}
          editedQuestionId={editedQuestionId}
        >
          {({ rawSeries, result, error }) => (
            <VisualizationPreview
              rawSeries={rawSeries}
              result={result}
              error={error}
            />
          )}
        </QuestionResultLoader>
      )}
    </Box>
  );
};

type VisualizationPreviewProps = Pick<
  QuestionResultLoaderChildrenProps,
  "rawSeries" | "result" | "error"
>;

export const VisualizationPreview = ({
  rawSeries,
  result,
  error,
}: VisualizationPreviewProps) => {
  const errorPayload = error || result?.error;
  const err = errorPayload
    ? getErrorMessage(errorPayload, t`Could not fetch preview`)
    : null;

  return (
    <Visualization
      rawSeries={rawSeries ?? undefined}
      error={err}
      queryBuilderMode="notebook"
      className={cx(
        S.PreviewVisualization,
        CS.bordered,
        CS.shadowed,
        CS.rounded,
        CS.bgWhite,
        {
          [CS.p2]: err,
        },
      )}
      style={{
        height: err ? "auto" : getPreviewHeightForResult(result),
      }}
    />
  );
};

function getPreviewHeightForResult(result: Dataset | null) {
  const rowCount = result ? result.data.rows.length : 1;
  return rowCount * ROW_HEIGHT + HEADER_HEIGHT + getScrollBarSize() + 2;
}
