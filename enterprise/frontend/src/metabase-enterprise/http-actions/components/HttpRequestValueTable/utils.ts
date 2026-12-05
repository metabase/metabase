import type { HttpRequestSecret, HttpRequestUsage } from "metabase-types/api";

import type { HttpRequestValueRow } from "./types";

type StoredHttpRequestValue = {
  name: string;
  set: true;
  used_by: HttpRequestUsage[];
};

type UnsetHttpRequestValue = Extract<HttpRequestSecret, { set: false }>;

function isStored<Stored extends StoredHttpRequestValue>(
  item: Stored | UnsetHttpRequestValue,
): item is Stored {
  return item.set;
}

/**
 * The rows of `items`, stored secrets or variables and the names that actions use and that aren't set. Names are unique
 * ignoring case but matched exactly, so a name that isn't set can differ only in case from a stored one, which then
 * can't be created.
 */
export function getHttpRequestValueRows<Stored extends StoredHttpRequestValue>(
  items: (Stored | UnsetHttpRequestValue)[],
): HttpRequestValueRow<Stored>[] {
  const stored = items.filter(isStored);
  return items.map((item) => ({
    id: item.name,
    name: item.name,
    usedBy: item.used_by,
    stored: isStored(item) ? item : undefined,
    caseClashName: isStored(item)
      ? undefined
      : stored.find(
          (other) => other.name.toLowerCase() === item.name.toLowerCase(),
        )?.name,
  }));
}

/** The names of `items`, secrets or variables, that this instance has set; undefined while they load. */
export function getSetNames(
  items: readonly { name: string; set: boolean }[] | undefined,
): ReadonlySet<string> | undefined {
  return items === undefined
    ? undefined
    : new Set(items.filter((item) => item.set).map(({ name }) => name));
}
