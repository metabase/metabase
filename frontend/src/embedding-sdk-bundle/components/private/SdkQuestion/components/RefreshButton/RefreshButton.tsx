import { type MouseEvent, type MouseEventHandler, useMemo } from "react";
import { t } from "ttag";

import { useSdkSelector } from "embedding-sdk-bundle/store";
import { getIsGuestEmbed } from "embedding-sdk-bundle/store/selectors";
import type { CommonStylingProps } from "embedding-sdk-bundle/types/props";
import { transformSdkQuestion } from "metabase/embedding-sdk/lib/transform-question";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { Button, Icon, Tooltip } from "metabase/ui";

import { useSdkQuestionContext } from "../../context";

/**
 * @interface
 * @expand
 * @category InteractiveQuestion
 */
export type RefreshButtonProps = CommonStylingProps & {
  /**
   * Callback function to be called when the button is clicked
   */
  onClick?: MouseEventHandler<HTMLButtonElement>;
};

/**
 * Button to run the current query. Only appears when automatic reruns are turned off for the database.
 *
 * @function
 * @category InteractiveQuestion
 * @param props
 */
export const RefreshButton = ({
  onClick,
  className,
  style,
}: RefreshButtonProps = {}) => {
  const { question, originalQuestion, queryQuestion, isQueryRunning, onRun } =
    useSdkQuestionContext();
  const isGuestEmbed = useSdkSelector(getIsGuestEmbed);

  const hasRequiredFilterViolation = useMemo(
    () =>
      question !== undefined &&
      getRequiredFilterState(question, originalQuestion).violation != null,
    [question, originalQuestion],
  );

  if (!question || isGuestEmbed || question.canAutoRun()) {
    return null;
  }

  const handleClick = async (e: MouseEvent<HTMLButtonElement>) => {
    onClick?.(e);
    const nextQuestion = await queryQuestion({ ignoreCache: true });
    onRun?.(nextQuestion && transformSdkQuestion(nextQuestion));
  };

  return (
    <Tooltip label={t`Refresh`}>
      <Button
        className={className}
        style={style}
        leftSection={<Icon name="refresh" />}
        aria-label={t`Refresh`}
        data-testid="refresh-button"
        disabled={isQueryRunning || hasRequiredFilterViolation}
        onClick={handleClick}
      />
    </Tooltip>
  );
};
