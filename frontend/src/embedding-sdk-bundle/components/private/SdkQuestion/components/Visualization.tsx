/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-member-access -- FIXME: any-typed values */
import cx from "classnames";
import { useEffect, useMemo } from "react";
import { c, t } from "ttag";

import type { FlexibleSizeProps } from "embedding-sdk-bundle/components/private/FlexibleSizeComponent";
import { FlexibleSizeComponent } from "embedding-sdk-bundle/components/private/FlexibleSizeComponent";
import {
  QuestionNotFoundError,
  SdkError,
  SdkLoader,
} from "embedding-sdk-bundle/components/private/PublicComponentWrapper";
import { shouldRunCardQuery } from "embedding-sdk-bundle/lib/sdk-question";
import { useSdkSelector } from "embedding-sdk-bundle/store";
import { getIsGuestEmbed } from "embedding-sdk-bundle/store/selectors";
import { useLocale } from "metabase/common/hooks/use-locale";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import CS from "metabase/css/core/index.css";
import { QueryVisualization } from "metabase/querying/components/QueryVisualization";
import {
  getPreExistingQuestionId,
  getRequiredColumnName,
  getRequiredFilterState,
  getRequiredFilterStoredCardId,
} from "metabase/querying/required-filter";
import type Question from "metabase-lib/v1/Question";

import { useSdkQuestionContext } from "../context";

/**
 * @interface
 * @expand
 * @category InteractiveQuestion
 */
export type QuestionVisualizationProps = FlexibleSizeProps;

/**
 * The main visualization component that renders the question results as a chart, table, or other visualization type.
 *
 * @function
 * @category InteractiveQuestion
 * @param props
 */
export const QuestionVisualization = ({
  height,
  width,
  className,
  style,
}: QuestionVisualizationProps) => {
  const { isLocaleLoading } = useLocale();
  const {
    question,
    originalQuestion,
    queryResults,
    mode,
    isQuestionLoading,
    isQueryRunning,
    navigateToNewCard,
    onNavigateBack,
    updateQuestion,
    originalId,
    onVisualizationChange,
  } = useSdkQuestionContext();
  const isGuestEmbed = useSdkSelector(getIsGuestEmbed);

  const display = useMemo(() => question?.display(), [question]);

  useEffect(() => {
    if (display && onVisualizationChange) {
      onVisualizationChange(display);
    }
  }, [display, onVisualizationChange]);

  const requiredFilterViolation = useMemo(
    () =>
      !isGuestEmbed && question
        ? getRequiredFilterState(question, originalQuestion).violation
        : null,
    [isGuestEmbed, question, originalQuestion],
  );

  const [result] = requiredFilterViolation ? [] : (queryResults ?? []);
  const card = question?.card();

  const untranslatedRawSeries = useMemo(
    () => (card ? [{ card, data: result && result.data }] : []),
    [card, result],
  );

  const rawSeries = PLUGIN_CONTENT_TRANSLATION.useTranslateSeries(
    untranslatedRawSeries,
  );

  // When visualizing a question for the first time, there is no query result yet.
  const isQueryResultLoading =
    question &&
    shouldRunCardQuery({ question, originalQuestion, isGuestEmbed }) &&
    !queryResults;

  if (isLocaleLoading || isQuestionLoading || isQueryResultLoading) {
    return <SdkLoader />;
  }

  if (!question) {
    if (originalId) {
      return <QuestionNotFoundError id={originalId} />;
    } else {
      return <SdkError message={t`Question not found`} />;
    }
  }

  return (
    <FlexibleSizeComponent
      height={height}
      width={width}
      className={className}
      style={style}
    >
      <QueryVisualization
        className={cx(CS.flexFull, CS.fullWidth, CS.fullHeight)}
        question={question}
        rawSeries={rawSeries}
        editedQuestionId={getPreExistingQuestionId(originalQuestion, question)}
        storedCardId={getRequiredFilterStoredCardId({
          question,
          originalQuestion,
        })}
        isRunning={isQueryRunning}
        isObjectDetail={false}
        isResultDirty={false}
        isNativeEditorOpen={false}
        result={result}
        noHeader
        mode={mode}
        hasColumnReordering
        emptyStateMessage={
          requiredFilterViolation
            ? c("{0} is a column name")
                .t`Add a filter on ${getRequiredColumnName(question.query(), requiredFilterViolation)} to run this question`
            : undefined
        }
        navigateToNewCardInsideQB={navigateToNewCard ?? undefined}
        onNavigateBack={onNavigateBack}
        onUpdateQuestion={(question: Question) =>
          updateQuestion(question, { run: false })
        }
      />
    </FlexibleSizeComponent>
  );
};
