import _ from "underscore";

import type { QuestionHistorySnapshot } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import type { Card, DatasetQuery, UnsavedCard } from "metabase-types/api";
import { isSavedCard } from "metabase-types/guards";

const getSavedCardId = (card: Card | UnsavedCard) =>
  isSavedCard(card) ? card.id : undefined;

const hasDatabase = (query: DatasetQuery) => query.database != null;

const areDatasetQueriesEqual = (query: DatasetQuery, other: DatasetQuery) => {
  if (_.isEqual(query, other)) {
    return true;
  }
  return hasDatabase(query) && hasDatabase(other)
    ? Lib.areQueriesEqual(query, other)
    : false;
};

/** Tells if two cards are the same undo step: the same saved card id, display, visualization settings and query. */
export function isSameHistoryCard(
  card: Card | UnsavedCard,
  other: Card | UnsavedCard,
) {
  return (
    getSavedCardId(card) === getSavedCardId(other) &&
    card.display === other.display &&
    _.isEqual(card.visualization_settings, other.visualization_settings) &&
    areDatasetQueriesEqual(card.dataset_query, other.dataset_query)
  );
}

export function isSameQuestionSnapshot(
  snapshot: QuestionHistorySnapshot,
  other: QuestionHistorySnapshot,
) {
  return (
    isSameHistoryCard(snapshot.card, other.card) &&
    _.isEqual(snapshot.parameterValues, other.parameterValues) &&
    _.isEqual(
      snapshot.summaryGeneratedExpressions,
      other.summaryGeneratedExpressions,
    )
  );
}

type GetCardToRestoreOptions = {
  snapshot: QuestionHistorySnapshot;
  current: QuestionHistorySnapshot;
  originalCard: Card | null;
  areBothNative: boolean;
};

/**
 * Builds the card that undo and redo put back.
 *
 * - When the step's card matches the saved version (`isSameHistoryCard`), the saved version comes
 *   back, so that a rename or a save after the step is kept.
 * - When the step and the current state are the same saved card, only the query, the display and the
 *   visualization settings come from the step. The other fields, such as `persisted` or `archived`,
 *   change without an undo step, so they come from the current card.
 * - When the step and the current state are both native, the current dataset query is kept:
 *   SQL, variables and database. Changes to a native query are not undo steps.
 */
export function getCardToRestore({
  snapshot,
  current,
  originalCard,
  areBothNative,
}: GetCardToRestoreOptions): Card | UnsavedCard {
  const stepCard =
    originalCard != null && isSameHistoryCard(snapshot.card, originalCard)
      ? originalCard
      : snapshot.card;
  const currentSavedCardId = getSavedCardId(current.card);
  const card =
    currentSavedCardId !== undefined &&
    getSavedCardId(stepCard) === currentSavedCardId
      ? {
          ...current.card,
          dataset_query: stepCard.dataset_query,
          display: stepCard.display,
          displayIsLocked: stepCard.displayIsLocked,
          visualization_settings: stepCard.visualization_settings,
        }
      : stepCard;

  if (areBothNative) {
    return { ...card, dataset_query: current.card.dataset_query };
  }
  return card;
}
