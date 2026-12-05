import type { Action, ThunkDispatch } from "@reduxjs/toolkit";
import _ from "underscore";

import { cardApi } from "metabase/api";
import { getVariableTemplateTags } from "metabase/querying/native";
import { loadMetadataForCard } from "metabase/questions/actions";
import { createThunkAction } from "metabase/redux";
import { setUIControls } from "metabase/redux/query-builder";
import type {
  Dispatch,
  GetState,
  QueryBuilderMode,
  State,
} from "metabase/redux/store";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { UPDATE_QUESTION, onCloseQuestionInfo } from "../../store/actions";
import {
  getIsShowingTemplateTagsEditor,
  getQueryBuilderMode,
  getQuestion,
  getRawSeries,
  getSummaryGeneratedExpressions,
} from "../../store/selectors";
import {
  type SummaryFormulaRename,
  reconcileSummaryFormulas,
  renameSummaryFormula,
} from "../../utils/summary-formulas";
import { getAdHocQuestionWithVizSettings } from "../../utils/viz-settings";
import { runQuestionQuery } from "../querying";
import { setQueryBuilderMode } from "../ui";
import { updateUrl } from "../url";

import { setIsShowingTemplateTagsEditor } from "./native";
import { computeQuestionPivotTable } from "./pivot-table";

function shouldTemplateTagEditorBeVisible({
  currentQuestion,
  newQuestion,
  isVisible,
  queryBuilderMode,
}: {
  currentQuestion?: Question;
  newQuestion: Question;
  isVisible: boolean;
  queryBuilderMode: QueryBuilderMode;
}): boolean {
  // variable tags are not supported by models, so don't change the visibility
  if (queryBuilderMode === "dataset") {
    return isVisible;
  }
  const isCurrentQuestionNative =
    currentQuestion && Lib.queryDisplayInfo(currentQuestion.query()).isNative;
  const isNewQuestionNative = Lib.queryDisplayInfo(
    newQuestion.query(),
  ).isNative;

  const previousTags = isCurrentQuestionNative
    ? getVariableTemplateTags(currentQuestion.query())
    : [];
  const nextTags = isNewQuestionNative
    ? getVariableTemplateTags(newQuestion.query())
    : [];
  if (nextTags.length > previousTags.length) {
    return true;
  } else if (nextTags.length === 0) {
    return false;
  }
  return isVisible;
}

export type UpdateQuestionOpts = {
  isInPlaceColumnChange?: boolean;
  /** A generated summary formula that the change renamed, so that the summary keeps owning it. */
  renamedFormula?: SummaryFormulaRename;
  run?: boolean;
  shouldUpdateUrl?: boolean;
  shouldStartAdHocQuestion?: boolean;
};

/**
 * Replaces the currently active question with the given Question object.
 */
export const updateQuestion = (
  newQuestion: Question,
  {
    run = false,
    isInPlaceColumnChange,
    renamedFormula,
    shouldStartAdHocQuestion = true,
    shouldUpdateUrl = false,
  }: UpdateQuestionOpts = {},
) => {
  return async (dispatch: Dispatch, getState: GetState) => {
    const currentQuestion = getQuestion(getState());
    const queryBuilderMode = getQueryBuilderMode(getState());

    newQuestion = getAdHocQuestionWithVizSettings({
      question: newQuestion,
      currentQuestion,
      isInPlaceColumnChange,
      onCloseQuestionInfo: () => dispatch(onCloseQuestionInfo()),
      shouldStartAdHocQuestion:
        shouldStartAdHocQuestion && queryBuilderMode !== "dataset",
    });

    if (!newQuestion.canAutoRun()) {
      run = false;
    }

    const rawSeries = getRawSeries(getState());

    const computedPivotQuestion = computeQuestionPivotTable({
      question: newQuestion,
      currentQuestion,
      rawSeries: rawSeries ?? undefined,
    });

    newQuestion = computedPivotQuestion.question;

    if (computedPivotQuestion.shouldRun !== null) {
      run =
        computedPivotQuestion.shouldRun ||
        (run && computedPivotQuestion.hasStaleResults);
    }

    const isNewQuestionNative = Lib.queryDisplayInfo(
      newQuestion.query(),
    ).isNative;

    // Native query should never be in notebook mode (metabase#12651)
    if (queryBuilderMode === "notebook" && isNewQuestionNative) {
      await dispatch(
        setQueryBuilderMode("view", {
          shouldUpdateUrl: false,
        }),
      );
    }

    newQuestion = newQuestion.applyTemplateTagParameters();

    const generatedExpressions = getSummaryGeneratedExpressions(getState());
    const reconciledExpressions = reconcileSummaryFormulas(
      newQuestion.query(),
      renamedFormula
        ? renameSummaryFormula(
            newQuestion.query(),
            generatedExpressions,
            renamedFormula,
          )
        : generatedExpressions,
    );
    const hasChangedExpressions =
      reconciledExpressions.length !== generatedExpressions.length ||
      reconciledExpressions.some(
        (expression, index) => expression !== generatedExpressions[index],
      );
    if (hasChangedExpressions) {
      dispatch(
        setUIControls({ summaryGeneratedExpressions: reconciledExpressions }),
      );
    }

    await dispatch({
      type: UPDATE_QUESTION,
      payload: { card: newQuestion.card() },
    });

    if (shouldUpdateUrl) {
      dispatch(updateUrl(null, { dirty: true }));
    }

    const isCurrentQuestionNative =
      currentQuestion && Lib.queryDisplayInfo(currentQuestion.query()).isNative;

    if (isCurrentQuestionNative || isNewQuestionNative) {
      const isVisible = getIsShowingTemplateTagsEditor(getState());
      const shouldBeVisible = shouldTemplateTagEditorBeVisible({
        currentQuestion,
        newQuestion,
        queryBuilderMode,
        isVisible,
      });
      if (isVisible !== shouldBeVisible) {
        dispatch(setIsShowingTemplateTagsEditor(shouldBeVisible));
      }
    }

    const currentDependencies = currentQuestion
      ? Lib.dependentMetadata(
          currentQuestion.query(),
          currentQuestion.id(),
          currentQuestion.type(),
        )
      : [];
    const nextDependencies = Lib.dependentMetadata(
      newQuestion.query(),
      newQuestion.id(),
      newQuestion.type(),
    );
    if (!_.isEqual(currentDependencies, nextDependencies)) {
      await dispatch(loadMetadataForCard(newQuestion.card()));
    }

    if (run) {
      dispatch(runQuestionQuery());
    }
  };
};

// just using the entity action doesn't cause the question/model to live update
// also calling updateQuestion ensures the view matches the server state
export const SET_ARCHIVED_QUESTION = "metabase/question/SET_ARCHIVED_QUESTION";
export const setArchivedQuestion = createThunkAction(
  SET_ARCHIVED_QUESTION,
  function (question: Question, archived: boolean = true) {
    return async function (dispatch: ThunkDispatch<State, unknown, Action>) {
      const card = await dispatch(
        cardApi.endpoints.getCard.initiate(
          { id: question.id() },
          { forceRefetch: true, subscribe: false },
        ),
      ).unwrap();
      await dispatch(
        updateQuestion(
          question.setCard({
            ...question.card(),
            archived,
            can_write: card.can_write,
            can_restore: card.can_restore,
            can_delete: card.can_delete,
          }),
          {
            shouldUpdateUrl: false,
            shouldStartAdHocQuestion: false,
            // results can change after entering/leaving the trash
            // due to references to questions in the trash or, so rerun after change
            run: true,
          },
        ),
      );

      if (archived) {
        dispatch(setUIControls({ isNativeEditorOpen: false }));
      }
    };
  },
);
