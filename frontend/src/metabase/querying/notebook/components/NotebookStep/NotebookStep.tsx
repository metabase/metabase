import cx from "classnames";
import { useCallback, useMemo } from "react";
import { c, t } from "ttag";

import { ExpandingContent } from "metabase/common/components/ExpandingContent";
import { useToggle } from "metabase/common/hooks/use-toggle";
import CS from "metabase/css/core/index.css";
import { getRequiredColumnName } from "metabase/querying/required-filter";
import { Box, Flex } from "metabase/ui";
import * as Lib from "metabase-lib";

import type {
  NotebookStep as INotebookStep,
  NotebookQueryUpdate,
  NotebookStepAction,
} from "../../types";
import {
  useNotebookContext,
  useRequiredFilterState,
} from "../Notebook/context";

import { NotebookActionButton } from "./NotebookActionButton";
import S from "./NotebookStep.module.css";
import { NotebookStepPreview } from "./NotebookStepPreview";
import { getStepConfig } from "./utils";

function hasLargeButton(action: NotebookStepAction) {
  return !getStepConfig(action.type).compact;
}

function getPreviewDisabledTooltip(
  query: Lib.Query,
  violation: Lib.RequiredFilterViolation,
  hasQuestionViolation: boolean,
): string {
  const columnName = getRequiredColumnName(query, violation);

  if (hasQuestionViolation) {
    return c("{0} is a column name")
      .t`Add a filter on ${columnName} to preview`;
  }

  return c("{0} is a column name")
    .t`Requires a filter on ${columnName}. Preview from the Filter step instead.`;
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

export function NotebookStep({
  step,
  isLastStep,
  isLastOpened,
  reportTimezone,
  openStep,
  updateQuery,
  readOnly = false,
}: NotebookStepProps) {
  const requiredFilter = useRequiredFilterState();
  const [isPreviewOpen, { turnOn: openPreview, turnOff: closePreview }] =
    useToggle(false);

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
    if (step.revert) {
      const reverted = step.revert(
        step.query,
        step.stageIndex,
        step.itemIndex ?? undefined,
      );
      updateQuery(reverted);
    }
  }, [step, updateQuery]);

  const { FilterBarStep } = useNotebookContext();
  const {
    title,
    color,
    Step: DefaultStep,
    StepHeader,
  } = getStepConfig(step.type);
  const Step =
    step.type === "filter" && FilterBarStep ? FilterBarStep : DefaultStep;

  const previewViolation = useMemo(
    () =>
      requiredFilter?.isEnforced && step.previewQuery != null
        ? Lib.requiredFilterViolation(step.previewQuery)
        : null,
    [requiredFilter?.isEnforced, step.previewQuery],
  );
  const isPreviewBlocked = previewViolation != null;
  const canPreview = step.previewQuery != null && !readOnly;
  const hasPreviewButton = canPreview && (!isPreviewOpen || isPreviewBlocked);
  const previewTooltip =
    previewViolation != null && step.previewQuery != null
      ? getPreviewDisabledTooltip(
          step.previewQuery,
          previewViolation,
          requiredFilter?.violation != null,
        )
      : t`Preview`;
  const revertViolatesRequiredFilter = useMemo(() => {
    if (
      step.type !== "filter" ||
      step.revert == null ||
      !requiredFilter?.isEnforced ||
      Lib.requiredFilterViolation(step.query) != null
    ) {
      return false;
    }
    const reverted = step.revert(
      step.query,
      step.stageIndex,
      step.itemIndex ?? undefined,
    );
    return Lib.requiredFilterViolation(reverted) != null;
  }, [step, requiredFilter?.isEnforced]);
  const canRevert =
    step.revert != null && !readOnly && !revertViolatesRequiredFilter;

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

        <Flex align="center">
          <Box flex={`1 1 ${(11 / 12) * 100}%`} maw="75rem">
            <Step
              step={step}
              query={step.query}
              stageIndex={step.stageIndex}
              color={color}
              updateQuery={updateQuery}
              isLastOpened={isLastOpened}
              reportTimezone={reportTimezone}
              readOnly={readOnly}
            />
          </Box>
          {!readOnly && (
            <Box flex={`1 1 ${(1 / 12) * 100}%`}>
              <Box
                className={cx(S.PreviewButton, {
                  [S.noPreviewButton]: !hasPreviewButton,
                })}
                component={NotebookActionButton}
                icon="play"
                title={previewTooltip}
                aria-label={t`Preview`}
                color={"text-disabled"}
                disabled={isPreviewBlocked}
                onClick={openPreview}
                data-testid="step-preview-button"
              />
            </Box>
          )}
        </Flex>

        {canPreview && !isPreviewBlocked && isPreviewOpen && (
          <NotebookStepPreview step={step} onClose={closePreview} />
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
