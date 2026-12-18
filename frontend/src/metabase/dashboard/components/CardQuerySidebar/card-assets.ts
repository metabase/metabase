import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { Card, CardId, DashboardCard, TableId } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  LINKED_CARD_IDS_SETTING,
  SPLIT_COUNTS_SETTING,
  getOriginQuestions,
} from "./actions";
import type { OriginQuestion } from "./card-draft";

/*
 * PROTOTYPE (Version D): what a dashboard card is made of, for a click on its title. The saved
 * questions, metrics and measures that were combined on it, each listed once.
 */

export type CardAsset =
  /** A question on the card itself: it opens with the dashboard's filters, as on any dashboard */
  | { kind: "own-question"; card: Card; name: string }
  /** The saved question that a part of the card was copied from */
  | { kind: "question"; id: CardId; name: string }
  | { kind: "metric"; id: CardId; name: string }
  | { kind: "measure"; id: number; tableId: TableId; name: string };

/**
 * The metric or measure that a query, as the API returns it, calculates, when that is all it
 * calculates. Read from the JSON, so that it works before the tables' metadata is loaded.
 */
function readSavedAggregation(datasetQuery: unknown) {
  if (!isObject(datasetQuery) || !Array.isArray(datasetQuery.stages)) {
    return null;
  }
  const stages: unknown[] = datasetQuery.stages;
  const [firstStage] = stages;
  const aggregations = stages
    .map((stage): unknown => (isObject(stage) ? stage.aggregation : null))
    .findLast((value) => Array.isArray(value) && value.length > 0);
  const clause: unknown =
    Array.isArray(aggregations) && aggregations.length === 1
      ? aggregations[0]
      : null;
  if (!Array.isArray(clause)) {
    return null;
  }
  const type: unknown = clause[0];
  const id: unknown = clause[2];
  if (typeof id !== "number") {
    return null;
  }
  if (type === "metric") {
    return { kind: "metric" as const, id };
  }
  const tableId = isObject(firstStage) ? firstStage["source-table"] : null;
  return type === "measure" && typeof tableId === "number"
    ? { kind: "measure" as const, id, tableId }
    : null;
}

function getAsset(
  card: Card,
  origin: OriginQuestion | null,
  /** Whether the card's panel made the question, and it isn't a saved one shown as it is */
  isBuiltHere: boolean,
): CardAsset {
  if (card.type === "metric") {
    return { kind: "metric", id: card.id, name: card.name };
  }
  if (origin != null) {
    // a question saved in the dashboard is changed in place, so the original is the card's own
    return origin.id === card.id
      ? { kind: "own-question", card, name: origin.name }
      : { kind: "question", ...origin };
  }
  // a saved question that uses a metric is still a question
  const saved = isBuiltHere ? readSavedAggregation(card.dataset_query) : null;
  return saved != null
    ? { ...saved, name: card.name }
    : { kind: "own-question", card, name: card.name };
}

const getAssetKey = (asset: CardAsset) =>
  asset.kind === "own-question"
    ? `question-${asset.card.id}`
    : `${asset.kind}-${asset.id}`;

/**
 * The assets on a dashboard card, in the order of its series. On a card with one question, a
 * copy of a saved question counts as that card's own: it opens as the card shows it.
 */
export function getCardAssets(dashcard: DashboardCard): CardAsset[] {
  if (!isQuestionDashCard(dashcard)) {
    return [];
  }
  const settings = dashcard.visualization_settings;
  const cards = [dashcard.card, ...(dashcard.series ?? [])];
  const origins = cards.length > 1 ? getOriginQuestions(settings) : [];
  // The card's panel always writes this setting, so without it the card is a plain question. The
  // API leaves `dashboard_id` out of a card's other series, so it can't tell.
  const hasBuiltCards = settings?.[SPLIT_COUNTS_SETTING] != null;
  const linkedCardIds: unknown = settings?.[LINKED_CARD_IDS_SETTING];
  const isLinked = (card: Card) =>
    Array.isArray(linkedCardIds) && linkedCardIds.includes(card.id);
  const assets = new Map<string, CardAsset>();
  cards.forEach((card, index) => {
    const asset = getAsset(
      card,
      origins[index] ?? null,
      hasBuiltCards && !isLinked(card),
    );
    const key = getAssetKey(asset);
    if (!assets.has(key)) {
      assets.set(key, asset);
    }
  });
  return [...assets.values()];
}
