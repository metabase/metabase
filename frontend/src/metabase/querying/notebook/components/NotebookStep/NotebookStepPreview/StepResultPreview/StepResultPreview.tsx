import cx from "classnames";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { HEADER_HEIGHT, ROW_HEIGHT } from "metabase/data-grid/constants";
import { Button, Flex } from "metabase/ui";
import { getScrollBarSize } from "metabase/utils/dom";
import Visualization from "metabase/visualizations/components/Visualization";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";

import type { QuestionResultLoaderChildrenProps } from "../QuestionResultLoader";
import { QuestionResultLoader } from "../QuestionResultLoader";
import { PREVIEW_BOX_CLASS_NAME, getPreviewErrorMessage } from "../utils";

import S from "./StepResultPreview.module.css";

type StepResultPreviewProps = {
  question: Question;
  isStale: boolean;
  onRefresh: () => void;
};

export const StepResultPreview = ({
  question,
  isStale,
  onRefresh,
}: StepResultPreviewProps) => {
  if (isStale) {
    return (
      <Flex
        align="center"
        justify="center"
        className={cx(CS.bordered, CS.shadowed, CS.rounded, CS.bgWhite, CS.p4)}
      >
        <Button onClick={onRefresh}>{t`Refresh`}</Button>
      </Flex>
    );
  }
  return (
    <QuestionResultLoader question={question}>
      {({ rawSeries, result, error }) => (
        <VisualizationPreview
          rawSeries={rawSeries}
          result={result}
          error={error}
        />
      )}
    </QuestionResultLoader>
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
