import * as Urls from "metabase/urls";
import { isSyncCompleted } from "metabase/utils/syncing";
import type { RecentItem } from "metabase-types/api";

const MAX_RECENTS = 5;

export function getDisplayedRecents(items: RecentItem[]) {
  return items
    .filter((item) => item.model !== "collection")
    .slice(0, MAX_RECENTS);
}

export function isItemActive(item: RecentItem) {
  return item.model !== "table" || isSyncCompleted(item.database);
}

export function isItemLoading(item: RecentItem) {
  return (
    item.model === "table" &&
    item.database != null &&
    !isSyncCompleted(item.database)
  );
}

export function getItemUrl(item: RecentItem) {
  return isItemActive(item) ? Urls.modelToUrl(item) : undefined;
}

export function getModeratedStatus(item: RecentItem) {
  return item.model !== "table" ? item.moderated_status : null;
}
