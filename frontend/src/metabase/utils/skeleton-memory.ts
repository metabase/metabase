import type { UserId } from "metabase-types/api";
import { isRecord } from "metabase-types/guards";

/**
 * Where one kind of skeleton keeps what it remembers between visits, so a
 * later load can draw the page as it last looked. Entries hold layout only,
 * never content.
 */
export type SkeletonMemoryStore<T> = {
  /** Unique among stores. Part of the storage key. */
  name: string;
  /** The least recently remembered entries are dropped beyond this. */
  maxEntries: number;
  /**
   * Checks an entry read back from storage, as a Yup schema does. An entry it
   * rejects by throwing is treated as not remembered.
   */
  schema: {
    validateSync: (value: unknown, options: { strict: true }) => T;
  };
};

const MEMORY_KEY_PREFIX = "metabase.skeleton-memory.";

const getMemoryKey = (storeName: string) => `${MEMORY_KEY_PREFIX}${storeName}`;

type MemoryEntry = { id: string; value: unknown };

/**
 * A store's entries, oldest first, if they were remembered for this user.
 * They're stored as a list: an object's numeric keys, such as entity ids, are
 * ordered by value rather than by age.
 */
function readMemoryEntries(storeName: string, userId: UserId): MemoryEntry[] {
  try {
    const stored: unknown = JSON.parse(
      window.localStorage.getItem(getMemoryKey(storeName)) ?? "null",
    );
    if (
      isRecord(stored) &&
      stored.userId === userId &&
      Array.isArray(stored.entries)
    ) {
      const entries: unknown[] = stored.entries;
      return entries.flatMap((entry) =>
        isRecord(entry) && typeof entry.id === "string"
          ? [{ id: entry.id, value: entry.value }]
          : [],
      );
    }
  } catch {
    // Storage is unavailable or holds something else: nothing is remembered
  }
  return [];
}

/** What `store` remembers under `entryId` for this user, if it's still valid. */
export function readSkeletonMemory<T>(
  store: SkeletonMemoryStore<T>,
  userId: UserId,
  entryId: string,
): T | undefined {
  const entry = readMemoryEntries(store.name, userId).find(
    ({ id }) => id === entryId,
  );
  if (entry?.value === undefined) {
    return undefined;
  }
  try {
    return store.schema.validateSync(entry.value, { strict: true });
  } catch {
    return undefined;
  }
}

/**
 * Remembers `value` under `entryId` for this user. Entries another user left
 * in the store are dropped, as are the oldest beyond the store's limit.
 */
export function writeSkeletonMemory<T>(
  store: SkeletonMemoryStore<T>,
  userId: UserId,
  entryId: string,
  value: T,
): void {
  const otherEntries = readMemoryEntries(store.name, userId).filter(
    ({ id }) => id !== entryId,
  );
  const keptEntries = [...otherEntries, { id: entryId, value }].slice(
    -store.maxEntries,
  );

  try {
    window.localStorage.setItem(
      getMemoryKey(store.name),
      JSON.stringify({ userId, entries: keptEntries }),
    );
  } catch {
    // Storage is full or unavailable: the next load draws its default skeleton
  }
}

/** Forgets everything skeletons remember, for every user. */
export function forgetSkeletonMemory(): void {
  try {
    Object.keys(window.localStorage)
      .filter((key) => key.startsWith(MEMORY_KEY_PREFIX))
      .forEach((key) => window.localStorage.removeItem(key));
  } catch {
    // Storage is unavailable: nothing was remembered
  }
}
