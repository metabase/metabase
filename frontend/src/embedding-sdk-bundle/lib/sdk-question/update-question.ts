/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import _ from "underscore";

import type { SdkQuestionState } from "embedding-sdk-bundle/types/question";
import { selectQuestionFromCard } from "metabase/metadata-store";
import {
  computeQuestionPivotTable,
  getAdHocQuestionWithVizSettings,
} from "metabase/query_builder";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { loadMetadataForCard } from "metabase/questions/actions";
import type { Dispatch, GetState } from "metabase/redux/store";
import { createRawSeries } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { ParameterValuesMap } from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";

import { runQuestionQueryForComponent } from "./run-question-query";

interface UpdateQuestionParams {
  previousQuestion: Question;
  nextQuestion: Question;
  originalQuestion?: Question;
  nextParameterValues: ParameterValuesMap;

  /**
   * When the question change is due to a drill thru action, it must be set to `true`
   * It includes everything that calls the `dataset` endpoint that accepts the `query` in payload:
   * - drills when clicking in a visualization
   * - filters
   * - breakouts
   *
   * For cases when the update change must call the `query` endpoint, it must be set to `false`:
   * - sql parameters change
   **/
  shouldStartAdHocQuestion: boolean;

  queryResults?: any[];
  signal?: AbortSignal;
  isGuestEmbed: boolean;
  token: EntityToken | null | undefined;

  /** Optimistic update the question in the query builder UI */
  optimisticUpdateQuestion: (question: Question) => void;

  /** Whether to run the query by default? */
  shouldRunQueryOnQuestionChange?: boolean;
}

export const updateQuestionSdk =
  (params: UpdateQuestionParams) =>
  async (dispatch: Dispatch, getState: GetState): Promise<SdkQuestionState> => {
    let {
      previousQuestion,
      nextQuestion,
      originalQuestion,
      nextParameterValues,
      shouldStartAdHocQuestion,
      signal,
      queryResults,
      optimisticUpdateQuestion: onQuestionChange,
      shouldRunQueryOnQuestionChange = false,
      isGuestEmbed,
      token,
    } = params;

    nextQuestion = getAdHocQuestionWithVizSettings({
      question: nextQuestion,
      currentQuestion: previousQuestion,
      shouldStartAdHocQuestion,
    });

    // With no earlier results, a just unblocked question would load forever.
    const clearsRequiredFilterViolation =
      getRequiredFilterState(previousQuestion, originalQuestion).violation !==
        null &&
      getRequiredFilterState(nextQuestion, originalQuestion).violation === null;

    if (
      !isGuestEmbed &&
      !nextQuestion.canAutoRun() &&
      !clearsRequiredFilterViolation
    ) {
      shouldRunQueryOnQuestionChange = false;
    }

    if (!isGuestEmbed) {
      nextQuestion = nextQuestion.applyTemplateTagParameters();
    }

    const rawSeries = createRawSeries({
      card: nextQuestion.card(),
      queryResult: queryResults?.[0],
      datasetQuery: undefined,
    });

    const computedPivotQuestion = computeQuestionPivotTable({
      question: nextQuestion,
      currentQuestion: previousQuestion,
      rawSeries: rawSeries ?? undefined,
    });

    nextQuestion = computedPivotQuestion.question;

    if (computedPivotQuestion.shouldRun !== null) {
      // TODO: should be uncommented when implementing https://linear.app/metabase/issue/EMB-190/add-the-query-run-button-to-the-embedding-sdk
      // shouldRunQueryOnQuestionChange = computedPivotQuestion.shouldRun;
      shouldRunQueryOnQuestionChange = true;
    }

    // Optimistic update the UI before we re-fetch the query metadata.
    onQuestionChange(nextQuestion);

    const currentDependencies = previousQuestion
      ? Lib.dependentMetadata(
          previousQuestion.query(),
          previousQuestion.id(),
          previousQuestion.type(),
        )
      : [];

    const nextDependencies = Lib.dependentMetadata(
      nextQuestion.query(),
      nextQuestion.id(),
      nextQuestion.type(),
    );

    if (!_.isEqual(currentDependencies, nextDependencies)) {
      await dispatch(loadMetadataForCard(nextQuestion.card(), { token }));
    }

    nextQuestion = selectQuestionFromCard(
      getState(),
      nextQuestion.card(),
      nextParameterValues,
    );

    // In most cases, we only update the question when the query change.
    // We don't usually run the query right away unless specified.
    if (shouldRunQueryOnQuestionChange) {
      return runQuestionQueryForComponent({
        question: nextQuestion,
        isGuestEmbed,
        token,
        originalQuestion,
        parameterValues: nextParameterValues,
        signal,
        dispatch,
      });
    }

    return { question: nextQuestion };
  };
