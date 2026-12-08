import {
  ALL_COLLECTIONS_ITEM,
  parseItem,
} from "metabase/embedding/permission-preview/item";

/** The item open in the frame: `?item=dashboard/3`, or All collections when there is none the frame can open. */
export function getItemLink(params: URLSearchParams) {
  const item = params.get("item");
  return item != null && parseItem(item) != null ? item : ALL_COLLECTIONS_ITEM;
}

export function setItemLink(params: URLSearchParams, item: string) {
  if (item === ALL_COLLECTIONS_ITEM) {
    params.delete("item");
  } else {
    params.set("item", item);
  }
}
