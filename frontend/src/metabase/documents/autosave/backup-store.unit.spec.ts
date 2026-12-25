import type { DocumentContent } from "metabase-types/api";

import {
  BACKUP_STORAGE_PREFIX,
  type DocumentBackupInput,
  MAX_BACKUPS_PER_USER,
  MAX_BACKUP_AGE_MS,
  MAX_BACKUP_SIZE,
  MAX_TOTAL_BACKUP_SIZE,
  getEntriesToPrune,
  pruneBackups,
  readBackup,
  removeBackup,
  subscribeToBackups,
  writeBackup,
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

const getStorageKey = (documentKey: number) =>
  `${BACKUP_STORAGE_PREFIX}.${USER_ID}.${documentKey}`;

/** Makes localStorage hold at most `capacity` characters of values. */
const limitStorage = (capacity: number) => {
  const setItem = Storage.prototype.setItem;
  jest
    .spyOn(Storage.prototype, "setItem")
    .mockImplementation(function (this: Storage, key, value) {
      const otherSize = Object.keys(this)
        .filter((otherKey) => otherKey !== key)
        .reduce(
          (size, otherKey) => size + (this.getItem(otherKey) ?? "").length,
          0,
        );
      if (otherSize + value.length > capacity) {
        throw new Error("QuotaExceededError");
      }
      setItem.call(this, key, value);
    });
};

describe("document backup store", () => {
  beforeEach(() => {
    localStorage.clear();
    jest.useFakeTimers();
    jest.setSystemTime(START_TIME);
  });

  afterEach(() => {
    jest.useRealTimers();
    jest.restoreAllMocks();
  });

  it("returns null when a document has no backup", () => {
    expect(readBackup(USER_ID, 1)).toBeNull();
  });

  it("stores one backup for each document, and a write replaces it", () => {
    expect(writeBackup(USER_ID, 1, createInput("First"))).toBe(true);
    jest.advanceTimersByTime(1000);
    expect(writeBackup(USER_ID, 1, createInput("Second"))).toBe(true);
    writeBackup(USER_ID, 2, createInput("Other document"));
    writeBackup(
      USER_ID,
      "new",
      createInput("New document", { baseUpdatedAt: null }),
    );

    expect(readBackup(USER_ID, 1)).toEqual({
      ...createInput("Second"),
      savedAt: START_TIME + 1000,
    });
    expect(readBackup(USER_ID, 2)?.body.document).toEqual(
      createContent("Other document"),
    );
    expect(readBackup(USER_ID, "new")?.baseUpdatedAt).toBeNull();
    expect(localStorage).toHaveLength(3);
  });

  it("returns the same object until the stored backup changes", () => {
    writeBackup(USER_ID, 1, createInput("First"));

    const backup = readBackup(USER_ID, 1);
    expect(readBackup(USER_ID, 1)).toBe(backup);

    writeBackup(USER_ID, 1, createInput("Second"));
    expect(readBackup(USER_ID, 1)).not.toBe(backup);
  });

  it("removes a backup", () => {
    writeBackup(USER_ID, 1, createInput());
    writeBackup(USER_ID, 2, createInput());

    removeBackup(USER_ID, 1);

    expect(readBackup(USER_ID, 1)).toBeNull();
    expect(readBackup(USER_ID, 2)).not.toBeNull();
  });

  it("keeps the backups of each user apart", () => {
    writeBackup(USER_ID, 1, createInput());

    expect(readBackup(USER_ID + 1, 1)).toBeNull();
  });

  it("returns null for a damaged backup", () => {
    localStorage.setItem(getStorageKey(1), "{not json");
    localStorage.setItem(
      getStorageKey(2),
      JSON.stringify({ title: "No body" }),
    );

    expect(readBackup(USER_ID, 1)).toBeNull();
    expect(readBackup(USER_ID, 2)).toBeNull();
  });

  it("does not store a backup that is too large, and keeps the one it has", () => {
    writeBackup(USER_ID, 1, createInput("Small"));

    expect(
      writeBackup(USER_ID, 1, createInput("x".repeat(MAX_BACKUP_SIZE))),
    ).toBe(false);

    expect(readBackup(USER_ID, 1)?.body.document).toEqual(
      createContent("Small"),
    );
  });

  it("does nothing when the browser refuses access to the storage", () => {
    const refuse = () => {
      throw new Error("SecurityError");
    };
    jest.spyOn(Storage.prototype, "getItem").mockImplementation(refuse);
    jest.spyOn(Storage.prototype, "setItem").mockImplementation(refuse);
    jest.spyOn(Storage.prototype, "removeItem").mockImplementation(refuse);
    jest.spyOn(Storage.prototype, "key").mockImplementation(refuse);

    expect(writeBackup(USER_ID, 1, createInput())).toBe(false);
    expect(readBackup(USER_ID, 1)).toBeNull();
    expect(() => removeBackup(USER_ID, 1)).not.toThrow();
    expect(() => pruneBackups(USER_ID)).not.toThrow();
  });

  it("deletes the oldest backups of other documents when the storage is full", () => {
    const text = "x".repeat(1000);
    const backupSize = JSON.stringify({
      ...createInput(text),
      savedAt: START_TIME,
    }).length;
    localStorage.setItem("other-feature", "kept");
    limitStorage(backupSize * 2 + 100);
    writeBackup(USER_ID, 1, createInput(text));
    jest.advanceTimersByTime(1000);
    writeBackup(USER_ID, 2, createInput(text));
    jest.advanceTimersByTime(1000);

    expect(writeBackup(USER_ID, 3, createInput(text))).toBe(true);

    expect(readBackup(USER_ID, 1)).toBeNull();
    expect(readBackup(USER_ID, 2)).not.toBeNull();
    expect(readBackup(USER_ID, 3)).not.toBeNull();
    expect(localStorage.getItem("other-feature")).toBe("kept");
  });

  it("reports a failed write when no space can be made", () => {
    limitStorage(50);

    expect(writeBackup(USER_ID, 1, createInput())).toBe(false);
    expect(readBackup(USER_ID, 1)).toBeNull();
  });

  it("prunes expired and damaged backups, and keeps other storage keys", () => {
    localStorage.setItem("other-feature", "kept");
    localStorage.setItem(getStorageKey(9), "{not json");
    writeBackup(USER_ID, 1, createInput("Old"));
    jest.advanceTimersByTime(MAX_BACKUP_AGE_MS + 1);
    writeBackup(USER_ID, 2, createInput("Fresh"));

    pruneBackups(USER_ID);

    expect(readBackup(USER_ID, 1)).toBeNull();
    expect(readBackup(USER_ID, 2)).not.toBeNull();
    expect(localStorage.getItem(getStorageKey(9))).toBeNull();
    expect(localStorage.getItem("other-feature")).toBe("kept");
  });

  it("tells subscribers about writes and removals, until they unsubscribe", () => {
    const listener = jest.fn<void, []>();
    const unsubscribe = subscribeToBackups(USER_ID, listener);

    writeBackup(USER_ID, 1, createInput());
    expect(listener).toHaveBeenCalledTimes(1);
    removeBackup(USER_ID, 1);
    expect(listener).toHaveBeenCalledTimes(2);
    removeBackup(USER_ID, 1);
    expect(listener).toHaveBeenCalledTimes(2);

    unsubscribe();
    writeBackup(USER_ID, 1, createInput());
    expect(listener).toHaveBeenCalledTimes(2);
  });

  it("tells subscribers about a change in another tab", () => {
    const listener = jest.fn<void, []>();
    const unsubscribe = subscribeToBackups(USER_ID, listener);

    window.dispatchEvent(
      new StorageEvent("storage", { key: getStorageKey(1) }),
    );
    window.dispatchEvent(new StorageEvent("storage", { key: "other-feature" }));

    expect(listener).toHaveBeenCalledTimes(1);
    unsubscribe();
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
