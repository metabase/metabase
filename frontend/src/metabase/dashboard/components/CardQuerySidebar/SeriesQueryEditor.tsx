import { useRef, useState } from "react";
import _ from "underscore";

import {
  useQuestionFromCardBuilder,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { Notebook } from "metabase/querying/notebook/components/Notebook";
import { loadMetadataForCard } from "metabase/questions/actions";
import { useDispatch, useSelector } from "metabase/redux";
import { getSetting } from "metabase/settings";
import { Box } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { DashCardId } from "metabase-types/api";

import S from "./CardQuerySidebar.module.css";
import { applyCardDraft } from "./actions";
import type { CardDraft } from "./card-draft";
import { getCombinedQuestion } from "./notebook-queries";
import { replaceSeriesQuery } from "./restore-session";

/**
 * PROTOTYPE: the query of one series in Metabase's notebook editor: its data, joins, custom
 * columns, filters, summary, sort and limit. Each change that can run is read back into the card
 * at once, so the chart on the dashboard follows the query. With no `seriesIds`, it starts a new
 * query, which becomes a new series as soon as it can run. It reads the series only when it
 * mounts: give it another `key` to open another query.
 */
export function SeriesQueryEditor({
  dashcardId,
  draft,
  seriesIds,
  onApply,
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
  /** The series whose query is open: several when the one query measures several things */
  seriesIds: readonly string[];
  /** Just before a change goes to the card: the card's new draft, and the query's series in it */
  onApply?: (draft: CardDraft, seriesIds: string[]) => void;
}) {
  const dispatch = useDispatch();
  const buildQuestion = useQuestionFromCardBuilder();
  const buildNewQuestion = useQuestionFromOptsBuilder();
  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );

  // The notebook starts from the series as the card shows it, and then keeps its own query:
  // a half-made step (an empty filter) is never part of the card
  const [question, setQuestion] = useState(() => {
    if (seriesIds.length === 0) {
      return buildNewQuestion({ cardType: "question" });
    }
    const series = draft.series.find((series) => series.id === seriesIds[0]);
    if (series == null) {
      return null;
    }
    return series.kind === "linked"
      ? buildQuestion(series.card)
      : (getCombinedQuestion(draft, seriesIds) ?? series.sourceQuestion);
  });

  // the series that this query made: one per thing it measures
  const seriesIdsRef = useRef<string[]>([...seriesIds]);
  const draftRef = useRef(draft);
  draftRef.current = draft;

  const handleUpdateQuestion = async (nextQuestion: Question) => {
    const getDependencies = (question: Question) =>
      Lib.dependentMetadata(question.query(), question.id(), question.type());
    let updatedQuestion = nextQuestion;
    if (
      question == null ||
      !_.isEqual(getDependencies(question), getDependencies(nextQuestion))
    ) {
      await dispatch(loadMetadataForCard(nextQuestion.card()));
      // built again, so that it has the metadata that was just loaded
      updatedQuestion = buildQuestion(nextQuestion.card());
    }
    setQuestion(updatedQuestion);
    if (!Lib.canRun(updatedQuestion.query(), updatedQuestion.type())) {
      return;
    }
    const result = replaceSeriesQuery(
      draftRef.current,
      seriesIdsRef.current,
      updatedQuestion,
    );
    seriesIdsRef.current = result.seriesIds;
    onApply?.(result.draft, result.seriesIds);
    dispatch(applyCardDraft({ dashcardId, draft: result.draft }));
  };

  if (question == null) {
    return null;
  }
  return (
    <Box className={S.QueryEditor} data-testid="series-query-editor">
      <Notebook
        question={question}
        isDirty
        isRunnable
        isResultDirty={false}
        reportTimezone={reportTimezone}
        hasVisualizeButton={false}
        updateQuestion={handleUpdateQuestion}
      />
    </Box>
  );
}
