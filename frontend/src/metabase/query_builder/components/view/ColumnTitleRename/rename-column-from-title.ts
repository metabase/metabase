import { setUIControls } from "metabase/redux/query-builder";
import type { Dispatch, GetState } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";

import { updateQuestion } from "../../../actions";
import {
  getFirstQueryResult,
  getQuestion,
  getSummaryGeneratedExpressions,
} from "../../../store/selectors";
import { rebuildSummaryFormulas } from "../../../utils/summary-formulas";

import { getColumnTitleRename } from "./get-column-title-rename";

/**
 * Renames the formula behind a result column to the title in its column settings. It reads the
 * question when it runs, so a title saved just before still counts.
 */
export const renameColumnFromTitle =
  (columnKey: string) => async (dispatch: Dispatch, getState: GetState) => {
    const question = getQuestion(getState());
    const column = getFirstQueryResult(getState())?.data?.cols.find(
      (column) => getColumnKey(column) === columnKey,
    );
    if (!question || !column) {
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

    const { renameDetail } = rename;
    if (renameDetail) {
      dispatch(
        setUIControls({
          summaryGeneratedExpressions: rebuildSummaryFormulas(
            rename.question.query(),
            getSummaryGeneratedExpressions(getState()),
            renameDetail.stageIndex,
            renameDetail,
          ),
        }),
      );
    }
    await dispatch(
      updateQuestion(rename.question, {
        run: true,
        isInPlaceColumnChange: true,
      }),
    );
  };
