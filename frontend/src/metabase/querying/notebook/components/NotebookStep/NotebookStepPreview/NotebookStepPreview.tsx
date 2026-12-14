import cx from "classnames";
import { useId, useMemo, useState } from "react";
import { useMount } from "react-use";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import {
  type DraftQuestionBuilder,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { Box, Flex, Icon } from "metabase/ui";
import { checkNotNull, isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import type { NotebookStep } from "../../../types";

import {
  CustomColumnPreview,
  CustomColumnPreviewBoundary,
  type CustomColumnPreviewSpec,
  getCustomColumnPreview,
} from "./CustomColumnPreview";
import { StepResultPreview } from "./StepResultPreview";
import { PREVIEW_ROWS_LIMIT } from "./constants";

type StepPreviewRun = {
  question: Question;
  customColumnPreview: CustomColumnPreviewSpec | null;
};

const getStepPreviewRun = (
  step: NotebookStep,
  buildQuestion: DraftQuestionBuilder,
): StepPreviewRun => {
  const customColumnPreview = getCustomColumnPreviewForStep(step);
  return {
    question: getPreviewQuestion(step, customColumnPreview, buildQuestion),
    customColumnPreview,
  };
};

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
  /** A new id shows the step's query as it is now, without Refresh. */
  runId: number;
  /** Set while the shown rows are out of date for a draft that Refresh runs. */
  onRefreshDraft?: () => void;
  onClose: () => void;
};

export const NotebookStepPreview = ({
  step,
  runId,
  onRefreshDraft,
  onClose,
}: NotebookStepPreviewProps) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const labelId = useId();
  const stepRun = useMemo(
    () => getStepPreviewRun(step, buildQuestion),
    [step, buildQuestion],
  );
  const [activeRun, setActiveRun] = useState(stepRun);
  const [activeRunId, setActiveRunId] = useState(runId);
  if (runId !== activeRunId) {
    setActiveRunId(runId);
    setActiveRun(stepRun);
  }

  const isStepChanged = useMemo(
    () => activeRun.question.isDirtyComparedTo(stepRun.question),
    [activeRun, stepRun],
  );
  const isStale = onRefreshDraft !== undefined || isStepChanged;
  const refresh = onRefreshDraft ?? (() => setActiveRun(stepRun));
  // a preview that opens with an edited draft shows that draft, not the applied formula
  useMount(() => onRefreshDraft?.());
  // the preview stays mounted across runs to keep its rows, so a crash ends with its run
  const [crashedRun, setCrashedRun] = useState<StepPreviewRun | null>(null);
  const hasCrashed = crashedRun === activeRun;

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
      {activeRun.customColumnPreview ? (
        <CustomColumnPreviewBoundary
          hasCrashed={hasCrashed}
          onCrash={() => setCrashedRun(activeRun)}
        >
          <CustomColumnPreview
            labelId={labelId}
            preview={activeRun.customColumnPreview}
            question={activeRun.question}
            isStale={isStale}
            onRefresh={refresh}
          />
        </CustomColumnPreviewBoundary>
      ) : (
        <StepResultPreview
          key={activeRunId}
          question={activeRun.question}
          isStale={isStale}
          onRefresh={refresh}
        />
      )}
    </Box>
  );
};
