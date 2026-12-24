import cx from "classnames";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { ExpandingContent } from "metabase/common/components/ExpandingContent";
import CS from "metabase/css/core/index.css";
import { Box } from "metabase/ui";

import type {
  NotebookStep as INotebookStep,
  NotebookQueryUpdate,
  NotebookStepAction,
  NotebookStepType,
} from "../../types";
import { hasEditableClause } from "../ExpressionStep/removed-dependents";
import { useNotebookContext } from "../Notebook/context";
import { useNotebookEditor } from "../NotebookEditorProvider";

import { NotebookActionButton } from "./NotebookActionButton";
import S from "./NotebookStep.module.css";
import { NotebookStepPreview } from "./NotebookStepPreview";
import { useStepPreview } from "./use-step-preview";
import { getStepConfig } from "./utils";

function hasLargeButton(action: NotebookStepAction) {
  return !getStepConfig(action.type).compact;
}

interface NotebookStepProps {
  step: INotebookStep;
  isLastStep: boolean;
  isLastOpened: boolean;
  reportTimezone: string;
  readOnly?: boolean;
  openStep: (id: string) => void;
  updateQuery: NotebookQueryUpdate;
}

const INLINE_EDITOR_STEP_TYPES: readonly NotebookStepType[] = [
  "expression",
  "filter",
  "summarize",
];

export function NotebookStep({
  step,
  isLastStep,
  isLastOpened,
  reportTimezone,
  openStep,
  updateQuery,
  readOnly = false,
}: NotebookStepProps) {
  const preview = useStepPreview(step);
  const { activeEditor, closeEditor, runAfterDiscard } = useNotebookEditor();
  const hasActiveEditor = activeEditor?.stepId === step.id;
  const previewStep = useMemo(
    () => ({ ...step, previewQuery: preview.previewQuery }),
    [step, preview.previewQuery],
  );

  const actionButtons = useMemo(() => {
    const actions = [];
    const hasLargeActionButtons =
      isLastStep && step.actions.some(hasLargeButton);

    actions.push(
      ...step.actions.map((action) => {
        const stepUi = getStepConfig(action.type);
        const title = stepUi.title;
        return {
          priority: stepUi.priority,
          button: (
            <NotebookActionButton
              key={`actionButton_${title}`}
              className={cx({
                [cx(CS.mr2, CS.mt2)]: isLastStep && hasLargeActionButtons,
                [CS.mr1]: !isLastStep || (isLastStep && !hasLargeActionButtons),
              })}
              large={hasLargeActionButtons}
              icon={stepUi.icon}
              color={stepUi.color}
              secondary={stepUi.secondary}
              title={title}
              aria-label={title}
              onClick={() => action.action({ openStep })}
            />
          ),
        };
      }),
    );

    actions.sort((a, b) => (b.priority || 0) - (a.priority || 0));

    return actions.map((action) => action.button);
  }, [step.actions, isLastStep, openStep]);

  const handleClickRevert = useCallback(() => {
    const { revert } = step;
    if (revert == null) {
      return;
    }
    const nextQuery = revert(
      step.query,
      step.stageIndex,
      step.itemIndex ?? undefined,
    );
    const removeStep = () => updateQuery(nextQuery);
    const removesActiveEditTarget =
      activeEditor?.target.type === "edit" &&
      !hasEditableClause(nextQuery, activeEditor.target.clause);
    if (hasActiveEditor || removesActiveEditTarget) {
      runAfterDiscard(() => {
        closeEditor();
        removeStep();
      });
    } else {
      removeStep();
    }
  }, [
    step,
    activeEditor,
    hasActiveEditor,
    updateQuery,
    runAfterDiscard,
    closeEditor,
  ]);

  const { FilterBarStep } = useNotebookContext();
  const {
    title,
    color,
    Step: DefaultStep,
    StepHeader,
  } = getStepConfig(step.type);
  const Step =
    step.type === "filter" && FilterBarStep ? FilterBarStep : DefaultStep;

  const canPreview = preview.previewQuery != null && !readOnly;
  const hasPreviewButton = !preview.isOpen && canPreview;
  const hasInlineEditor = INLINE_EDITOR_STEP_TYPES.includes(step.type);
  const canRevert = step.revert != null && !readOnly;

  return (
    <ExpandingContent isInitiallyOpen={!isLastOpened} isOpen>
      <Box className={S.StepRoot} data-testid={step.testID}>
        <Box w={`${(11 / 12) * 100}%`} maw="75rem">
          <StepHeader
            step={step}
            title={title}
            color={color}
            canRevert={canRevert}
            onRevert={handleClickRevert}
          />
        </Box>

        <Box
          className={cx(S.StepRow, { [S.withInlineEditor]: hasInlineEditor })}
        >
          <Box className={S.StepContent}>
            <Step
              step={step}
              query={step.query}
              stageIndex={step.stageIndex}
              color={color}
              updateQuery={updateQuery}
              isLastOpened={isLastOpened}
              reportTimezone={reportTimezone}
              readOnly={readOnly}
              draftPreview={preview.draftPreview}
            />
          </Box>
          {!readOnly && (
            <Box className={S.PreviewColumn}>
              <Box
                className={cx(S.PreviewButton, {
                  [S.noPreviewButton]: !hasPreviewButton,
                })}
                component={NotebookActionButton}
                icon="play"
                title={t`Preview`}
                color={"text-disabled"}
                onClick={preview.open}
                data-testid="step-preview-button"
              />
            </Box>
          )}
        </Box>

        {canPreview && preview.isOpen && (
          <NotebookStepPreview
            step={previewStep}
            runId={preview.runId}
            onRefreshDraft={preview.draftRefresh}
            onClose={preview.hide}
          />
        )}

        {actionButtons.length > 0 && !readOnly && (
          <Box mt="sm" data-testid="action-buttons">
            {actionButtons}
          </Box>
        )}
      </Box>
    </ExpandingContent>
  );
}
