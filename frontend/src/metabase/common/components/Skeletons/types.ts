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
