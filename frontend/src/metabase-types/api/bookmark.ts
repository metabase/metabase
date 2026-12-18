import type { CardId, CardType } from "./card";
import type {
  CollectionAuthorityLevel,
  CollectionId,
  CollectionType,
} from "./collection";
import type { DashboardId } from "./dashboard";
import type { DocumentId } from "./document";
import type { CardDisplayType } from "./visualization";

export const BOOKMARK_TYPES = [
  "card",
  "collection",
  "dashboard",
  "snippet",
  "indexed-entity",
  "transform",
  "document",
  "table",
  "measure",
  "exploration",
] as const;
export type BookmarkType = (typeof BOOKMARK_TYPES)[number];
export type BookmarkId = string;

export interface Bookmark {
  authority_level?: CollectionAuthorityLevel;
  card_id?: string;
  display?: CardDisplayType;
  id: BookmarkId;
  item_id: number;
  name: string;
  type: BookmarkType;
  /**
   * Defined only when bookmark.type is "card"
   */
  card_type?: CardType;
  /**
   * Defined only when bookmark.type is "collection"
   */
  is_remote_synced?: boolean;
  collection_type?: CollectionType;
}

export interface BookmarkOrdering {
  type: BookmarkType;
  item_id: number;
}

export interface CreateBookmarkRequest {
  id: CardId | CollectionId | DashboardId | DocumentId;
  type: BookmarkType;
}

export interface DeleteBookmarkRequest {
  id: CardId | CollectionId | DashboardId | DocumentId;
  type: BookmarkType;
}

export interface ReorderBookmarksRequest {
  orderings: BookmarkOrdering[];
}
