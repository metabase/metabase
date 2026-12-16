import cx from "classnames";
import { useId, useMemo, useState } from "react";
import { useMount } from "react-use";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import type { ExpressionPartsPrinter } from "metabase/querying/expressions";
import { Box, Flex, Icon } from "metabase/ui";

import type { NotebookStep } from "../../../types";

import {
  CustomColumnPreview,
  CustomColumnPreviewBoundary,
  CustomColumnPreviewLoader,
  FilterPreview,
} from "./CustomColumnPreview";
import { StepResultPreview } from "./StepResultPreview";
import { type StepPreviewRun, getStepPreviewRun } from "./step-preview-run";
import { useSummaryPreviewPrinter } from "./use-summary-preview-printer";

type NotebookStepPreviewProps = {
  step: NotebookStep;
  runId: number;
  onRefreshDraft: (() => void) | null;
  onClose: () => void;
};

export const NotebookStepPreview = ({
  step,
  runId,
  onRefreshDraft,
  onClose,
}: NotebookStepPreviewProps) => {
  const labelId = useId();
  const summaryPrinter = useSummaryPreviewPrinter(step.type === "summarize");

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
      {summaryPrinter.isLoading ? (
        <CustomColumnPreviewLoader />
      ) : (
        <StepPreviewContent
          step={step}
          runId={runId}
          labelId={labelId}
          summaryPrinter={summaryPrinter.printer}
          onRefreshDraft={onRefreshDraft}
        />
      )}
    </Box>
  );
};

type StepPreviewContentProps = {
  step: NotebookStep;
  runId: number;
  labelId: string;
  summaryPrinter: ExpressionPartsPrinter | null;
  onRefreshDraft: (() => void) | null;
};

/** Mounts once the preview can be built, so that its first run is the one that it shows. */
const StepPreviewContent = ({
  step,
  runId,
  labelId,
  summaryPrinter,
  onRefreshDraft,
}: StepPreviewContentProps) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const stepRun = useMemo(
    () => getStepPreviewRun(step, buildQuestion, summaryPrinter),
    [step, buildQuestion, summaryPrinter],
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
  const isStale = onRefreshDraft !== null || isStepChanged;
  const refresh = onRefreshDraft ?? (() => setActiveRun(stepRun));
  // a preview that opens with an edited draft shows that draft, not the applied formula
  useMount(() => onRefreshDraft?.());
  // the preview stays mounted across runs to keep its rows, so a crash ends with its run
  const [crashedRun, setCrashedRun] = useState<StepPreviewRun | null>(null);
  const hasCrashed = crashedRun === activeRun;

  const { columnPreview, filterPreview } = activeRun;
  const boundaryProps = {
    hasCrashed,
    onCrash: () => setCrashedRun(activeRun),
  };
  if (filterPreview) {
    return (
      <CustomColumnPreviewBoundary {...boundaryProps}>
        <FilterPreview
          labelId={labelId}
          preview={filterPreview}
          question={activeRun.question}
          isStale={isStale}
          onRefresh={refresh}
        />
      </CustomColumnPreviewBoundary>
    );
  }
  if (columnPreview) {
    return (
      <CustomColumnPreviewBoundary {...boundaryProps}>
        <CustomColumnPreview
          labelId={labelId}
          preview={columnPreview}
          question={activeRun.question}
          isStale={isStale}
          onRefresh={refresh}
        />
      </CustomColumnPreviewBoundary>
    );
  }
  return (
    <StepResultPreview
      key={activeRunId}
      question={activeRun.question}
      isStale={isStale}
      onRefresh={refresh}
    />
  );
};
