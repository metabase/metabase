import cx from "classnames";
import { useId, useMemo, useState } from "react";
import { t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import CS from "metabase/css/core/index.css";
import { HEADER_HEIGHT, ROW_HEIGHT } from "metabase/data-grid/constants";
import {
  type DraftQuestionBuilder,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { Box, Button, Flex, Icon } from "metabase/ui";
import { getScrollBarSize } from "metabase/utils/dom";
import { checkNotNull, isNotNull } from "metabase/utils/types";
import Visualization from "metabase/visualizations/components/Visualization";
import * as Lib from "metabase-lib";
import type { Dataset } from "metabase-types/api";

import type { NotebookStep } from "../../../types";

import {
  CustomColumnPreview,
  CustomColumnPreviewError,
  type CustomColumnPreviewSpec,
  getCustomColumnPreview,
} from "./CustomColumnPreview";
import S from "./NotebookStepPreview.module.css";
import type { QuestionResultLoaderChildrenProps } from "./QuestionResultLoader";
import { QuestionResultLoader } from "./QuestionResultLoader";
import { PREVIEW_ROWS_LIMIT } from "./constants";
import { PREVIEW_BOX_CLASS_NAME, getPreviewErrorMessage } from "./utils";

const getPreviewQuestion = (
  step: NotebookStep,
  customColumnPreview: CustomColumnPreviewSpec | null,
  buildQuestion: DraftQuestionBuilder,
) => {
  if (customColumnPreview) {
    return buildTableQuestion(customColumnPreview.query, buildQuestion);
  }
  const { stageIndex } = step;
  const previewQuery = checkNotNull(step.previewQuery);
  const limit = Lib.currentLimit(previewQuery, stageIndex);
  const hasSuitableLimit = limit !== null && limit <= PREVIEW_ROWS_LIMIT;
  const queryWithLimit = hasSuitableLimit
    ? previewQuery
    : Lib.limit(previewQuery, stageIndex, PREVIEW_ROWS_LIMIT);

  return buildTableQuestion(queryWithLimit, buildQuestion);
};

const buildTableQuestion = (
  query: Lib.Query,
  buildQuestion: DraftQuestionBuilder,
) =>
  buildQuestion({ dataset_query: Lib.toJsQuery(query) })
    .setDisplay("table")
    .setSettings({ "table.pivot": false });

const getCustomColumnPreviewForStep = (step: NotebookStep) => {
  if (step.type !== "expression" || !isNotNull(step.previewQuery)) {
    return null;
  }
  try {
    return getCustomColumnPreview(step.previewQuery, step.stageIndex);
  } catch {
    // Lib can throw for a query that the focused preview doesn't support. The step's
    // standard preview, shown on null, still shows correct rows for it.
    return null;
  }
};

type NotebookStepPreviewProps = {
  step: NotebookStep;
  onClose: () => void;
};

export const NotebookStepPreview = ({
  step,
  onClose,
}: NotebookStepPreviewProps) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const labelId = useId();
  const customColumnPreview = useMemo(
    () => getCustomColumnPreviewForStep(step),
    [step],
  );
  const previewQuestion = useMemo(
    () => getPreviewQuestion(step, customColumnPreview, buildQuestion),
    [step, customColumnPreview, buildQuestion],
  );
  const [activeQuestion, setActiveQuestion] = useState(previewQuestion);

  const refresh = () => {
    setActiveQuestion(previewQuestion);
  };

  const isDirty = useMemo(
    () => activeQuestion.isDirtyComparedTo(previewQuestion),
    [activeQuestion, previewQuestion],
  );

  return (
    <Box pt="lg" data-testid="preview-root">
      <Flex justify="space-between" align="center" mb="sm">
        <span id={labelId} className={CS.textBold}>{t`Preview`}</span>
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
      {isDirty ? (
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
      ) : (
        <QuestionResultLoader question={activeQuestion}>
          {({ rawSeries, result, error }) =>
            customColumnPreview ? (
              <ErrorBoundary errorComponent={CustomColumnPreviewError}>
                <CustomColumnPreview
                  labelId={labelId}
                  preview={customColumnPreview}
                  rawSeries={rawSeries}
                  result={result}
                  error={error}
                />
              </ErrorBoundary>
            ) : (
              <VisualizationPreview
                rawSeries={rawSeries}
                result={result}
                error={error}
              />
            )
          }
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
  const err = getPreviewErrorMessage(error, result);

  return (
    <Visualization
      rawSeries={rawSeries ?? undefined}
      error={err}
      queryBuilderMode="notebook"
      className={cx(S.PreviewVisualization, PREVIEW_BOX_CLASS_NAME, {
        [CS.p2]: err,
      })}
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
