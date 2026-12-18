import { c } from "ttag";

/** Who owns an item: `key` tells owners apart, `name` is what the list shows. */
export interface OwnerIdentity {
  key: string;
  name: string;
}

export interface OwnerCount extends OwnerIdentity {
  itemCount: number;
}

export interface OwnerCounts {
  /** Most items first, then by name */
  owners: OwnerCount[];
  unownedCount: number;
}

/**
 * Counts the items of each owner. Items for which `getOwner` returns `null`
 * are counted in `unownedCount`.
 */
export function countOwners<T>(
  items: readonly T[],
  getOwner: (item: T) => OwnerIdentity | null,
): OwnerCounts {
  const ownersByKey = new Map<string, OwnerCount>();
  let unownedCount = 0;

  for (const item of items) {
    const owner = getOwner(item);
    if (owner == null) {
      unownedCount += 1;
      continue;
    }
    const counted = ownersByKey.get(owner.key);
    ownersByKey.set(owner.key, {
      ...owner,
      itemCount: (counted?.itemCount ?? 0) + 1,
    });
  }

  const owners = [...ownersByKey.values()].sort(
    (a, b) => b.itemCount - a.itemCount || a.name.localeCompare(b.name),
  );
  return { owners, unownedCount };
}

/** What an owner cell says when there is no owner. */
export function getNoOwnerLabel(): string {
  return c("Shown in the Owner column of an item that has no owner").t`None`;
}
