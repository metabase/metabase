import { setUIControls } from "metabase/redux/query-builder";
import type { Dispatch, GetState } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type { VisualizationSettings } from "metabase-types/api";

import {
  getDatasetEditorTab,
  getFirstQueryResult,
  getPreviousQueryBuilderMode,
  getQueryBuilderMode,
  getQuestion,
  getSummaryGeneratedExpressions,
} from "../store/selectors";
import { getColumnTitleRename } from "../utils/column-title-rename";
import { rebuildSummaryFormulas } from "../utils/summary-formulas";

import { updateQuestion } from "./core";

export const onUpdateVisualizationSettings =
  (settings: Partial<VisualizationSettings>) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const question = getQuestion(getState());

    const previousQueryBuilderMode = getPreviousQueryBuilderMode(getState());
    const queryBuilderMode = getQueryBuilderMode(getState());
    const datasetEditorTab = getDatasetEditorTab(getState());
    const isEditingDatasetColumns =
      queryBuilderMode === "dataset" && datasetEditorTab === "columns";
    const wasJustEditingModel =
      previousQueryBuilderMode === "dataset" && queryBuilderMode !== "dataset";
    const changedSettings = Object.keys(settings);
    const isColumnWidthResetEvent =
      changedSettings.length === 1 &&
      changedSettings.includes("table.column_widths") &&
      settings["table.column_widths"] === undefined;

    if (
      !question ||
      ((isEditingDatasetColumns || wasJustEditingModel) &&
        isColumnWidthResetEvent)
    ) {
      return;
    }

    // The check allows users without data permission to resize/rearrange columns
    const { isEditable } = Lib.queryDisplayInfo(question.query());
    await dispatch(
      updateQuestion(question.updateSettings(settings), {
        shouldUpdateUrl: isEditable,
      }),
    );
  };

export const onReplaceAllVisualizationSettings =
  (settings: VisualizationSettings, newQuestion?: Question) =>
  async (dispatch: Dispatch, getState: GetState) => {
    const question = newQuestion ?? getQuestion(getState());
    if (question) {
      const updatedQuestion = question.setSettings(settings);
      const { isEditable } = Lib.queryDisplayInfo(updatedQuestion.query());
      const hasWritePermissions = isEditable;

      await dispatch(
        updateQuestion(updatedQuestion, {
          // rerun the query when it is changed alongside settings
          run: newQuestion != null && hasWritePermissions,
          shouldUpdateUrl: hasWritePermissions,
        }),
      );
    }
  };

/**
 * Renames the clause behind a result column to the title in its column settings. It reads the
 * question when it runs, so a title saved just before still counts.
 *
 * A database that does not run queries automatically keeps the title as a display setting,
 * because a renamed clause would hide the results until the user runs the query.
 */
export const renameColumnFromTitle =
  (columnKey: string) => async (dispatch: Dispatch, getState: GetState) => {
    const question = getQuestion(getState());
    const column = getFirstQueryResult(getState())?.data?.cols.find(
      (column) => getColumnKey(column) === columnKey,
    );
    if (!question || !column || !question.canAutoRun()) {
      return;
    }
    const { isNative, isEditable } = Lib.queryDisplayInfo(question.query());
    const rename =
      !isNative && isEditable
        ? getColumnTitleRename(question, column)
        : undefined;
    if (!rename) {
      return;
    }

    const { question: nextQuestion, renamedFormula } = rename;
    if (renamedFormula) {
      const nextQuery = nextQuestion.query();
      dispatch(
        setUIControls({
          summaryGeneratedExpressions: rebuildSummaryFormulas(
            nextQuery,
            getSummaryGeneratedExpressions(getState()),
            Lib.stageCount(nextQuery) - 1,
            renamedFormula,
          ),
        }),
      );
    }
    await dispatch(
      updateQuestion(nextQuestion, { run: true, isInPlaceColumnChange: true }),
    );
  };
