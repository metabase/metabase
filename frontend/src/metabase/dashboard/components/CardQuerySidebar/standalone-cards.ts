import { useMemo, useSyncExternalStore } from "react";

import { datasetApi } from "metabase/api/dataset";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import type { Dispatch } from "metabase/redux/store";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { extendCardWithDashcardSettings } from "metabase/viz-core";
import type {
  Card,
  CardId,
  DashCardId,
  DashboardCard,
  Dataset,
  QuestionDashboardCard,
  RawSeries,
} from "metabase-types/api";

import { forgetCardDraft } from "./card-drafts";

// PROTOTYPE: a card that the card panel edits outside a dashboard, e.g. a chart in a document.
// It is shaped like a dashboard card so that the panel works on it unchanged, and lives in
// memory only: whoever shows the card keeps what should outlive the page.
type StandaloneCard = {
  dashcard: DashboardCard;
  data: Record<CardId, Dataset>;
};

const cards = new Map<DashCardId, StandaloneCard>();
/** Which standalone card shows the question `cardId`, e.g. the one a document chart embeds */
const cardIdsByQuestion = new Map<CardId, DashCardId>();
const listeners = new Set<() => void>();
// far from the ids that new dashboard cards and new questions get
let nextStandaloneId = -1_000_000;

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function notify() {
  listeners.forEach((listener) => listener());
}

export const isStandaloneCard = (id: DashCardId) => cards.has(id);

export const getStandaloneDashCard = (id: DashCardId) =>
  cards.get(id)?.dashcard;

export function getStandaloneCardId(questionId: CardId) {
  return cardIdsByQuestion.get(questionId);
}

/** Says that the question `questionId` is the one a standalone card shows, e.g. after it was copied. */
export function linkStandaloneCard(questionId: CardId, id: DashCardId) {
  if (cardIdsByQuestion.get(questionId) !== id) {
    cardIdsByQuestion.set(questionId, id);
    notify();
  }
}

/** The question `questionId` is shown as it is saved again, and not by a standalone card. */
export function unlinkStandaloneCard(questionId: CardId) {
  if (cardIdsByQuestion.delete(questionId)) {
    notify();
  }
}

function getNextStandaloneId(): DashCardId {
  const id = nextStandaloneId--;
  // when this file is hot reloaded the ids start over, and the drafts of the cards that had them
  // before are still there
  forgetCardDraft(id);
  return id;
}

/** A new standalone card that shows `card` and, with it on one chart, `series`. */
export function createStandaloneCard({
  card,
  series = [],
  settings = {},
}: {
  card: Card;
  series?: Card[];
  settings?: DashboardCard["visualization_settings"];
}): DashCardId {
  const id = getNextStandaloneId();
  // only what the panel reads: a standalone card isn't on a dashboard's grid
  const dashcard: Partial<QuestionDashboardCard> = {
    id,
    card,
    card_id: card.id,
    series,
    visualization_settings: settings,
    parameter_mappings: [],
  };
  // the fields of a dashboard's grid are never read on a standalone card
  cards.set(id, { dashcard: dashcard as QuestionDashboardCard, data: {} });
  cardIdsByQuestion.set(card.id, id);
  notify();
  return id;
}

/** A new standalone card with nothing on it yet, to add a series to. */
export function createEmptyStandaloneCard(): DashCardId {
  const id = getNextStandaloneId();
  // without `card_id` it isn't taken for a question's card, until it gets its first series
  const dashcard: Partial<DashboardCard> = { id, visualization_settings: {} };
  // the fields of a dashboard's grid are never read on a standalone card
  cards.set(id, { dashcard: dashcard as DashboardCard, data: {} });
  notify();
  return id;
}

export function updateStandaloneDashCard(
  id: DashCardId,
  attributes: Partial<DashboardCard>,
) {
  const current = cards.get(id);
  if (current != null) {
    cards.set(id, {
      ...current,
      // the attributes are those of the kind of card that `current` is
      dashcard: { ...current.dashcard, ...attributes } as DashboardCard,
    });
    notify();
  }
}

/** Runs the query of one of a standalone card's questions, and keeps its results. */
export async function loadStandaloneCardData(
  dispatch: Dispatch,
  id: DashCardId,
  card: Card,
) {
  if (card.dataset_query == null) {
    return;
  }
  try {
    const dataset =
      // runRtkEndpoint gives the endpoint's result with no type
      (await runRtkEndpoint(
        { ...card.dataset_query, parameters: [] },
        dispatch,
        datasetApi.endpoints.getAdhocQuery,
      )) as Dataset;
    const current = cards.get(id);
    if (current != null) {
      cards.set(id, {
        ...current,
        data: { ...current.data, [card.id]: dataset },
      });
      notify();
    }
  } catch (error) {
    console.error("Failed to load the card's data", error);
  }
}

export function useStandaloneCard(id: DashCardId | undefined) {
  return useSyncExternalStore(subscribe, () =>
    id == null ? undefined : cards.get(id),
  );
}

/** The standalone card that shows the question `questionId`, if there is one. */
export function useStandaloneCardOfQuestion(questionId: CardId | undefined) {
  const id = useSyncExternalStore(subscribe, () =>
    questionId == null ? undefined : cardIdsByQuestion.get(questionId),
  );
  const card = useStandaloneCard(id);
  return card == null || id == null ? null : { id, ...card };
}

/**
 * What a standalone card draws: its questions with their results, the first one with the card's
 * own display settings. `null` until the first question has results.
 */
export function useStandaloneSeries(
  standaloneCard: StandaloneCard | null | undefined,
): RawSeries | null {
  return useMemo(() => {
    const dashcard = standaloneCard?.dashcard;
    if (dashcard == null || !isQuestionDashCard(dashcard)) {
      return null;
    }
    const { card } = dashcard;
    const data = standaloneCard?.data ?? {};
    const dataset = data[card.id];
    if (dataset?.data == null) {
      return null;
    }
    const series = dashcard.series ?? [];
    return [
      {
        ...dataset,
        card: {
          ...card,
          visualization_settings: extendCardWithDashcardSettings(
            card,
            dashcard.visualization_settings,
          ).visualization_settings,
        },
      },
      ...series.flatMap((seriesCard) => {
        const seriesDataset = data[seriesCard.id];
        return seriesDataset?.data == null
          ? []
          : [{ ...seriesDataset, card: seriesCard }];
      }),
    ];
  }, [standaloneCard]);
}
