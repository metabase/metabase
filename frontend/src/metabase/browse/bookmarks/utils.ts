import type { CardType } from "metabase-types/api";

import type {
  BookmarkListItem,
  BookmarkedItemModel,
  MockScenario,
} from "./types";

const MODEL_BY_CARD_TYPE: Record<CardType, BookmarkedItemModel> = {
  question: "card",
  model: "dataset",
  metric: "metric",
};

export function getBookmarkedItemModel(
  bookmark: BookmarkListItem,
): BookmarkedItemModel {
  return bookmark.type === "card"
    ? MODEL_BY_CARD_TYPE[bookmark.card_type]
    : bookmark.type;
}

/** Reads the `?mock=empty|error` query param that selects a stubbed state. */
export function getMockScenario(mockParam: string | null): MockScenario {
  return mockParam === "empty" || mockParam === "error"
    ? mockParam
    : "populated";
}
