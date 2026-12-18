import * as Yup from "yup";

import type { SkeletonMemoryStore } from "./types";
import {
  forgetSkeletonMemory,
  getSkeletonLineWidth,
  readSkeletonMemory,
  toSkeletonFiller,
  writeSkeletonMemory,
} from "./utils";

const layoutSchema = Yup.object({ rows: Yup.number().required() });

type Layout = Yup.InferType<typeof layoutSchema>;

const USER_ID = 1;
const OTHER_USER_ID = 2;

const createStore = (
  opts?: Partial<SkeletonMemoryStore<Layout>>,
): SkeletonMemoryStore<Layout> => ({
  name: "test-layouts",
  maxEntries: 3,
  schema: layoutSchema,
  ...opts,
});

/** Writes whatever a past version of the app, or anything else, might have. */
const createUncheckedStore = (name: string): SkeletonMemoryStore<unknown> => ({
  name,
  maxEntries: 3,
  schema: { validateSync: (value) => value },
});

const overwriteStorage = (value: string) => {
  Object.keys(window.localStorage).forEach((key) =>
    window.localStorage.setItem(key, value),
  );
};

describe("getSkeletonLineWidth", () => {
  const LINE_COUNT = 50;
  const lineIndexes = Array.from({ length: LINE_COUNT }, (_, index) => index);

  it("gives every line a width in percent, however many there are", () => {
    lineIndexes.forEach((index) => {
      expect(getSkeletonLineWidth(index)).toMatch(/^\d+%$/);
    });
  });

  it("gives a line the same width every time", () => {
    lineIndexes.forEach((index) => {
      expect(getSkeletonLineWidth(index)).toBe(getSkeletonLineWidth(index));
    });
  });

  it("gives neighboring lines different widths", () => {
    lineIndexes.slice(1).forEach((index) => {
      expect(getSkeletonLineWidth(index)).not.toBe(
        getSkeletonLineWidth(index - 1),
      );
    });
  });
});

describe("toSkeletonFiller", () => {
  it("keeps the length, the case and everything that isn't a letter or digit", () => {
    expect(toSkeletonFiller("Q3 Revenue, by region (2024)!")).toBe(
      "X0 Xxxxxxx, xx xxxxxx (0000)!",
    );
  });

  it("returns an empty string for an empty string", () => {
    expect(toSkeletonFiller("")).toBe("");
  });

  it.each([
    "Orders by Month 2024",
    "Élodie's café №5",
    "Продажи за 2024 год",
    "売上 ２０２４",
    "مبيعات ٢٠٢٤",
    "ΑΒΓ αβγ ½ Ⅷ",
    "user@example.com",
  ])("leaks no letters or digits of %p", (text) => {
    const filler = toSkeletonFiller(text);

    expect(filler).toHaveLength(text.length);
    expect(filler.replace(/[Xx0]/g, "")).not.toMatch(/[\p{L}\p{N}]/u);
  });
});

describe("skeleton memory", () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    jest.restoreAllMocks();
    window.localStorage.clear();
  });

  it("returns what was remembered for the user under the entry", () => {
    const store = createStore();

    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });
    writeSkeletonMemory(store, USER_ID, "dashboard-2", { rows: 9 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toEqual({
      rows: 4,
    });
    expect(readSkeletonMemory(store, USER_ID, "dashboard-2")).toEqual({
      rows: 9,
    });
  });

  it("returns nothing for an entry that was never remembered", () => {
    const store = createStore();

    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-2")).toBeUndefined();
  });

  it("replaces what was remembered under the same entry", () => {
    const store = createStore();

    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });
    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 7 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toEqual({
      rows: 7,
    });
  });

  it("keeps each store's entries apart", () => {
    const tables = createStore({ name: "test-tables" });
    const lists = createStore({ name: "test-lists" });

    writeSkeletonMemory(tables, USER_ID, "page", { rows: 4 });
    writeSkeletonMemory(lists, USER_ID, "page", { rows: 9 });

    expect(readSkeletonMemory(tables, USER_ID, "page")).toEqual({ rows: 4 });
    expect(readSkeletonMemory(lists, USER_ID, "page")).toEqual({ rows: 9 });
  });

  it("doesn't return another user's entries", () => {
    const store = createStore();

    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });

    expect(
      readSkeletonMemory(store, OTHER_USER_ID, "dashboard-1"),
    ).toBeUndefined();
  });

  it("drops another user's entries when a user remembers something", () => {
    const store = createStore();

    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });
    writeSkeletonMemory(store, OTHER_USER_ID, "dashboard-2", { rows: 9 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toBeUndefined();
    expect(readSkeletonMemory(store, OTHER_USER_ID, "dashboard-2")).toEqual({
      rows: 9,
    });
  });

  it.each([
    { stored: { rows: "4" } },
    { stored: { columns: 4 } },
    { stored: "4 rows" },
    { stored: null },
  ])("ignores a stored entry that isn't valid: $stored", ({ stored }) => {
    const store = createStore();

    writeSkeletonMemory(
      createUncheckedStore(store.name),
      USER_ID,
      "dashboard-1",
      stored,
    );

    expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toBeUndefined();
  });

  it("still returns the valid entries stored next to an invalid one", () => {
    const store = createStore();

    writeSkeletonMemory(
      createUncheckedStore(store.name),
      USER_ID,
      "dashboard-1",
      { rows: "4" },
    );
    writeSkeletonMemory(store, USER_ID, "dashboard-2", { rows: 9 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-2")).toEqual({
      rows: 9,
    });
  });

  it("drops the oldest entries beyond the store's limit", () => {
    const store = createStore({ maxEntries: 2 });

    writeSkeletonMemory(store, USER_ID, "first", { rows: 1 });
    writeSkeletonMemory(store, USER_ID, "second", { rows: 2 });
    writeSkeletonMemory(store, USER_ID, "third", { rows: 3 });

    expect(readSkeletonMemory(store, USER_ID, "first")).toBeUndefined();
    expect(readSkeletonMemory(store, USER_ID, "second")).toEqual({ rows: 2 });
    expect(readSkeletonMemory(store, USER_ID, "third")).toEqual({ rows: 3 });
  });

  it("counts an entry as new again when it's remembered again", () => {
    const store = createStore({ maxEntries: 2 });

    writeSkeletonMemory(store, USER_ID, "first", { rows: 1 });
    writeSkeletonMemory(store, USER_ID, "second", { rows: 2 });
    writeSkeletonMemory(store, USER_ID, "first", { rows: 10 });
    writeSkeletonMemory(store, USER_ID, "third", { rows: 3 });

    expect(readSkeletonMemory(store, USER_ID, "first")).toEqual({ rows: 10 });
    expect(readSkeletonMemory(store, USER_ID, "second")).toBeUndefined();
    expect(readSkeletonMemory(store, USER_ID, "third")).toEqual({ rows: 3 });
  });

  it("drops the oldest entries when entries are named by numeric ids", () => {
    const store = createStore({ maxEntries: 2 });

    writeSkeletonMemory(store, USER_ID, "30", { rows: 1 });
    writeSkeletonMemory(store, USER_ID, "20", { rows: 2 });
    writeSkeletonMemory(store, USER_ID, "10", { rows: 3 });

    expect(readSkeletonMemory(store, USER_ID, "30")).toBeUndefined();
    expect(readSkeletonMemory(store, USER_ID, "20")).toEqual({ rows: 2 });
    expect(readSkeletonMemory(store, USER_ID, "10")).toEqual({ rows: 3 });
  });

  it.each(["{not json", "null", "42", "[]", '"text"', '{"entries":"none"}'])(
    "treats corrupted storage as nothing remembered: %s",
    (corrupted) => {
      const store = createStore();
      writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });

      overwriteStorage(corrupted);

      expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toBeUndefined();
    },
  );

  it("remembers again over corrupted storage", () => {
    const store = createStore();
    writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 });
    overwriteStorage("{not json");

    writeSkeletonMemory(store, USER_ID, "dashboard-2", { rows: 9 });

    expect(readSkeletonMemory(store, USER_ID, "dashboard-2")).toEqual({
      rows: 9,
    });
  });

  it("remembers nothing, without throwing, when storage is unavailable", () => {
    const store = createStore();
    const unavailable = () => {
      throw new DOMException("The operation is insecure.", "SecurityError");
    };
    jest.spyOn(Storage.prototype, "getItem").mockImplementation(unavailable);
    jest.spyOn(Storage.prototype, "setItem").mockImplementation(unavailable);
    jest.spyOn(Storage.prototype, "removeItem").mockImplementation(unavailable);

    expect(() =>
      writeSkeletonMemory(store, USER_ID, "dashboard-1", { rows: 4 }),
    ).not.toThrow();
    expect(readSkeletonMemory(store, USER_ID, "dashboard-1")).toBeUndefined();
    expect(() => forgetSkeletonMemory()).not.toThrow();
  });

  describe("forgetSkeletonMemory", () => {
    it("clears every store", () => {
      const tables = createStore({ name: "test-tables" });
      const lists = createStore({ name: "test-lists" });
      writeSkeletonMemory(tables, USER_ID, "page", { rows: 4 });
      writeSkeletonMemory(lists, USER_ID, "page", { rows: 9 });

      forgetSkeletonMemory();

      expect(readSkeletonMemory(tables, USER_ID, "page")).toBeUndefined();
      expect(readSkeletonMemory(lists, USER_ID, "page")).toBeUndefined();
    });

    it("leaves everything else in storage alone", () => {
      window.localStorage.setItem("unrelated-preference", "kept");
      writeSkeletonMemory(createStore(), USER_ID, "page", { rows: 4 });

      forgetSkeletonMemory();

      expect(window.localStorage.getItem("unrelated-preference")).toBe("kept");
      expect(window.localStorage).toHaveLength(1);
    });
  });
});
