import _ from "underscore";

import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import {
  type CardDraft,
  type SeriesDraft,
  getSeriesLabel,
  getSeriesQuestion,
} from "./card-draft";

const STAGE_INDEX = -1;

/** One query of a card, with the series it makes: one per thing it measures. */
export type NotebookQuery = { seriesIds: string[]; label: string };

/** A series' query without what it measures. Series with the same one can share a query. */
function getQueryWithoutValues(question: Question) {
  const query = question.query();
  const rest = Lib.aggregations(query, STAGE_INDEX).reduce(
    (result, clause) => Lib.removeClause(result, STAGE_INDEX, clause),
    query,
  );
  return Lib.canonicalizeLibUuids({ query: Lib.toJsQuery(rest) });
}

const getQuestion = (draft: CardDraft, series: SeriesDraft) =>
  series.kind === "built"
    ? getSeriesQuestion(series, draft.breakouts, draft.view, draft.splits)
    : null;

/**
 * PROTOTYPE (Version D): the card's queries, as the notebook edits them. Series with the same
 * data, filters and groupings are one query that measures several things. A series from another
 * table, or a linked question, is a query of its own. The series in `keptSeriesIds` stay one
 * query, e.g. the one that is being edited.
 */
export function getNotebookQueries(
  draft: CardDraft,
  keptSeriesIds: readonly string[] = [],
): NotebookQuery[] {
  const groups: { series: SeriesDraft[]; rest: unknown; isKept: boolean }[] =
    [];
  draft.series.forEach((series) => {
    const isKept = keptSeriesIds.includes(series.id);
    const question = isKept ? null : getQuestion(draft, series);
    const rest = question == null ? null : getQueryWithoutValues(question);
    const group = groups.find((group) =>
      isKept
        ? group.isKept
        : !group.isKept && rest != null && _.isEqual(group.rest, rest),
    );
    if (group != null) {
      group.series.push(series);
    } else {
      groups.push({ series: [series], rest, isKept });
    }
  });
  return groups.map(({ series }) => ({
    seriesIds: series.map(({ id }) => id),
    label: series.map(getSeriesLabel).join(", "),
  }));
}

/** One question that measures what all these series do. They come from [[getNotebookQueries]]. */
export function getCombinedQuestion(
  draft: CardDraft,
  seriesIds: readonly string[],
): Question | null {
  const [first, ...others] = draft.series
    .filter((series) => seriesIds.includes(series.id))
    .flatMap((series) => getQuestion(draft, series) ?? []);
  if (first == null) {
    return null;
  }
  return first.setQuery(
    others
      .flatMap((question) => Lib.aggregations(question.query(), STAGE_INDEX))
      .reduce(
        (query, clause) => Lib.aggregate(query, STAGE_INDEX, clause),
        first.query(),
      ),
  );
}
