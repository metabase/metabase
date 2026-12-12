import type {
  Bookmark,
  BookmarkType,
  CardType,
  Collection,
  LastEditInfo,
} from "metabase-types/api";

import type { BOOKMARKED_ITEM_MODELS } from "./constants";

export type BookmarkedItemModel = (typeof BOOKMARKED_ITEM_MODELS)[number];

type BookmarkTarget =
  | { type: Extract<BookmarkType, "card">; card_type: CardType }
  | { type: Extract<BookmarkType, "dashboard" | "collection"> };

/**
 * A row of the bookmarks page: a bookmark, plus the collection the bookmarked
 * item lives in and its last edit.
 */
export type BookmarkListItem = Pick<Bookmark, "id" | "item_id" | "name"> &
  BookmarkTarget & {
    collection: Pick<Collection, "id" | "name">;
    "last-edit-info"?: LastEditInfo;
  };

export type MockScenario = "populated" | "empty" | "error";
