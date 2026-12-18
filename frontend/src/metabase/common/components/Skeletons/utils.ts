import type { UserId } from "metabase-types/api";
import { isRecord } from "metabase-types/guards";

import type { SkeletonMemoryStore } from "./types";

// Uneven widths keep stacked skeleton lines from looking mechanically uniform.
// They're fixed rather than random so a skeleton doesn't reshuffle on re-render.
const SKELETON_LINE_WIDTHS = [
  "70%",
  "55%",
  "80%",
  "45%",
  "65%",
  "75%",
  "50%",
  "60%",
];

/** A natural-looking width for the line at `index` in a list of lines. */
export function getSkeletonLineWidth(index: number): string {
  return SKELETON_LINE_WIDTHS[index % SKELETON_LINE_WIDTHS.length];
}

const FILLER_UPPERCASE = "X";
const FILLER_LOWERCASE = "x";
const FILLER_DIGIT = "0";

/**
 * Replaces every letter and digit with filler of the same case, so the result
 * takes up about as much room as `text` but holds none of its content. Use it
 * for text a skeleton remembers between visits.
 */
export function toSkeletonFiller(text: string): string {
  return text.replace(/\p{Lu}|\p{L}|\p{N}/gu, (character) => {
    if (/\p{Lu}/u.test(character)) {
      return FILLER_UPPERCASE;
    }
    return /\p{N}/u.test(character) ? FILLER_DIGIT : FILLER_LOWERCASE;
  });
}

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
