import type { DocumentContent } from "metabase-types/api";

import {
  BACKUP_STORAGE_PREFIX,
  type DocumentBackupInput,
  MAX_BACKUPS_PER_USER,
  MAX_BACKUP_AGE_MS,
  MAX_BACKUP_SIZE,
  MAX_TOTAL_BACKUP_SIZE,
  createDocumentBackupStore,
  getEntriesToPrune,
} from "./backup-store";

const USER_ID = 1;
const START_TIME = 1_700_000_000_000;

const createContent = (text: string): DocumentContent => ({
  type: "doc",
  content: [{ type: "paragraph", content: [{ type: "text", text }] }],
});

const createInput = (
  text = "Text",
  opts: Partial<DocumentBackupInput> = {},
): DocumentBackupInput => ({
  sessionId: "session",
  title: "Title",
  baseUpdatedAt: "2025-01-01T00:00:00Z",
  body: {
    document: createContent(text),
    draftCards: {},
    draftCardOriginalIds: {},
  },
  ...opts,
});

const setup = ({
  userId = USER_ID,
  storage = localStorage,
}: { userId?: number; storage?: Storage } = {}) => {
  const clock = { time: START_TIME };
  const store = createDocumentBackupStore({
    userId,
    storage,
    now: () => clock.time,
  });
  return { store, clock };
};

/** A storage that holds at most `capacity` characters of values. */
const createLimitedStorage = (capacity: number): Storage => {
  const items = new Map<string, string>();
  const getSize = () =>
    [...items.values()].reduce((size, value) => size + value.length, 0);
  return {
    get length() {
      return items.size;
    },
    key: (index) => [...items.keys()][index] ?? null,
    getItem: (key) => items.get(key) ?? null,
    setItem: (key, value) => {
      const currentSize = items.get(key)?.length ?? 0;
      if (getSize() - currentSize + value.length > capacity) {
        throw new Error("QuotaExceededError");
      }
      items.set(key, value);
    },
    removeItem: (key) => {
      items.delete(key);
    },
    clear: () => items.clear(),
  };
};

describe("document backup store", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("returns null when a document has no backup", () => {
    const { store } = setup();

    expect(store.read(1)).toBeNull();
  });

  it("stores one backup for each document, and a write replaces it", () => {
    const { store, clock } = setup();

    expect(store.write(1, createInput("First"))).toBe(true);
    clock.time += 1000;
    expect(store.write(1, createInput("Second"))).toBe(true);
    store.write(2, createInput("Other document"));
    store.write("new", createInput("New document", { baseUpdatedAt: null }));

    expect(store.read(1)).toEqual({
      ...createInput("Second"),
      savedAt: START_TIME + 1000,
    });
    expect(store.read(2)?.body.document).toEqual(
      createContent("Other document"),
    );
    expect(store.read("new")?.baseUpdatedAt).toBeNull();
    expect(localStorage).toHaveLength(3);
  });

  it("returns the same object until the stored backup changes", () => {
    const { store } = setup();
    store.write(1, createInput("First"));

    const backup = store.read(1);
    expect(store.read(1)).toBe(backup);

    store.write(1, createInput("Second"));
    expect(store.read(1)).not.toBe(backup);
  });

  it("removes a backup", () => {
    const { store } = setup();
    store.write(1, createInput());
    store.write(2, createInput());

    store.remove(1);

    expect(store.read(1)).toBeNull();
    expect(store.read(2)).not.toBeNull();
  });

  it("keeps the backups of each user apart", () => {
    const { store } = setup({ userId: 1 });
    const { store: otherStore } = setup({ userId: 2 });

    store.write(1, createInput());

    expect(otherStore.read(1)).toBeNull();
  });

  it("returns null for a damaged backup", () => {
    const { store } = setup();
    localStorage.setItem(`${BACKUP_STORAGE_PREFIX}.${USER_ID}.1`, "{not json");
    localStorage.setItem(
      `${BACKUP_STORAGE_PREFIX}.${USER_ID}.2`,
      JSON.stringify({ title: "No body" }),
    );

    expect(store.read(1)).toBeNull();
    expect(store.read(2)).toBeNull();
  });

  it("does not store a backup that is too large, and keeps the one it has", () => {
    const { store } = setup();
    store.write(1, createInput("Small"));

    expect(store.write(1, createInput("x".repeat(MAX_BACKUP_SIZE)))).toBe(
      false,
    );

    expect(store.read(1)?.body.document).toEqual(createContent("Small"));
  });

  it("does nothing when the browser gives no storage", () => {
    const store = createDocumentBackupStore({ userId: USER_ID, storage: null });

    expect(store.write(1, createInput())).toBe(false);
    expect(store.read(1)).toBeNull();
    expect(() => store.remove(1)).not.toThrow();
    expect(() => store.prune()).not.toThrow();
  });

  it("deletes the oldest backups of other documents when the storage is full", () => {
    const text = "x".repeat(1000);
    const backupSize = JSON.stringify({
      ...createInput(text),
      savedAt: START_TIME,
    }).length;
    const storage = createLimitedStorage(backupSize * 2 + 100);
    storage.setItem("other-feature", "kept");
    const { store, clock } = setup({ storage });
    store.write(1, createInput(text));
    clock.time += 1000;
    store.write(2, createInput(text));
    clock.time += 1000;

    expect(store.write(3, createInput(text))).toBe(true);

    expect(store.read(1)).toBeNull();
    expect(store.read(2)).not.toBeNull();
    expect(store.read(3)).not.toBeNull();
    expect(storage.getItem("other-feature")).toBe("kept");
  });

  it("reports a failed write when no space can be made", () => {
    const storage = createLimitedStorage(50);
    const { store } = setup({ storage });

    expect(store.write(1, createInput())).toBe(false);
    expect(store.read(1)).toBeNull();
  });

  it("prunes expired and damaged backups, and keeps other storage keys", () => {
    const { store, clock } = setup();
    localStorage.setItem("other-feature", "kept");
    localStorage.setItem(`${BACKUP_STORAGE_PREFIX}.${USER_ID}.9`, "{not json");
    store.write(1, createInput("Old"));
    clock.time += MAX_BACKUP_AGE_MS + 1;
    store.write(2, createInput("Fresh"));

    store.prune();

    expect(store.read(1)).toBeNull();
    expect(store.read(2)).not.toBeNull();
    expect(
      localStorage.getItem(`${BACKUP_STORAGE_PREFIX}.${USER_ID}.9`),
    ).toBeNull();
    expect(localStorage.getItem("other-feature")).toBe("kept");
  });

  it("tells subscribers about writes and removals, until they unsubscribe", () => {
    const { store } = setup();
    const listener = jest.fn();
    const unsubscribe = store.subscribe(listener);

    store.write(1, createInput());
    expect(listener).toHaveBeenCalledTimes(1);
    store.remove(1);
    expect(listener).toHaveBeenCalledTimes(2);
    store.remove(1);
    expect(listener).toHaveBeenCalledTimes(2);

    unsubscribe();
    store.write(1, createInput());
    expect(listener).toHaveBeenCalledTimes(2);
  });

  it("tells subscribers about a change in another tab", () => {
    const { store } = setup();
    const listener = jest.fn();
    store.subscribe(listener);

    window.dispatchEvent(
      new StorageEvent("storage", {
        key: `${BACKUP_STORAGE_PREFIX}.${USER_ID}.1`,
      }),
    );
    window.dispatchEvent(new StorageEvent("storage", { key: "other-feature" }));

    expect(listener).toHaveBeenCalledTimes(1);
  });
});

describe("getEntriesToPrune", () => {
  const entry = (
    index: number,
    opts: { size?: number; age?: number } = {},
  ) => ({
    storageKey: `key-${index}`,
    size: opts.size ?? 100,
    savedAt: START_TIME - (opts.age ?? index),
  });

  it("keeps the newest backups up to the count limit", () => {
    const entries = Array.from(
      { length: MAX_BACKUPS_PER_USER + 2 },
      (_item, i) => entry(i),
    );

    expect(getEntriesToPrune(entries, START_TIME)).toEqual([
      `key-${MAX_BACKUPS_PER_USER}`,
      `key-${MAX_BACKUPS_PER_USER + 1}`,
    ]);
  });

  it("keeps the newest backups up to the total size limit", () => {
    const size = MAX_TOTAL_BACKUP_SIZE / 2;
    const entries = [
      entry(2, { size }),
      entry(0, { size }),
      entry(1, { size }),
    ];

    expect(getEntriesToPrune(entries, START_TIME)).toEqual(["key-2"]);
  });

  it("prunes nothing when all backups are inside the limits", () => {
    expect(getEntriesToPrune([entry(0), entry(1)], START_TIME)).toEqual([]);
  });
});
