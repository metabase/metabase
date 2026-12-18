import type { DraftQuestionBuilder } from "metabase/metadata-store";
import type { ExpressionPartsPrinter } from "metabase/querying/expressions";
import { checkNotNull, isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import type { NotebookStep } from "../../../types";

import {
  type StepPreviewSpec,
  getCustomColumnPreview,
  getFilterPreview,
  getSummaryPreview,
} from "./CustomColumnPreview";
import { PREVIEW_ROWS_LIMIT } from "./constants";

export type StepPreviewRun = {
  question: Question;
  columnPreview: StepPreviewSpec | null;
};

/**
 * Without `summaryPrinter`, which names the aggregations inside the summaries, a summarize
 * step gets the standard preview.
 */
export const getStepPreviewRun = (
  step: NotebookStep,
  buildQuestion: DraftQuestionBuilder,
  summaryPrinter: ExpressionPartsPrinter | null,
): StepPreviewRun => {
  const columnPreview = getColumnPreviewForStep(step, summaryPrinter);
  return {
    question: getPreviewQuestion(step, columnPreview, buildQuestion),
    columnPreview,
  };
};

const getPreviewQuestion = (
  step: NotebookStep,
  columnPreview: StepPreviewSpec | null,
  buildQuestion: DraftQuestionBuilder,
) => {
  if (columnPreview) {
    return buildTableQuestion(columnPreview.query, buildQuestion);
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

const getColumnPreviewForStep = (
  step: NotebookStep,
  summaryPrinter: ExpressionPartsPrinter | null,
): StepPreviewSpec | null => {
  const { previewQuery, stageIndex } = step;
  if (!isNotNull(previewQuery)) {
    return null;
  }
  try {
    if (step.type === "expression") {
      return getCustomColumnPreview(previewQuery, stageIndex);
    }
    if (step.type === "summarize" && summaryPrinter !== null) {
      return getSummaryPreview(previewQuery, stageIndex, summaryPrinter);
    }
    if (step.type === "filter") {
      return getFilterPreview(previewQuery, stageIndex);
    }
    return null;
  } catch {
    // Lib can throw for a query that the focused preview doesn't support. The step's
    // standard preview, shown on null, still shows correct rows for it.
    return null;
  }
};
