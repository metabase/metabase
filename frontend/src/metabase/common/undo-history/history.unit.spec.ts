import {
  MAX_UNDO_HISTORY_ENTRIES,
  UNDO_HISTORY_COALESCE_WINDOW_MS,
  type UndoHistoryRecordInput,
  type UndoHistoryState,
  canRedo,
  canUndo,
  createUndoHistory,
  recordUndoHistoryEntry,
  redoUndoHistoryEntry,
  undoUndoHistoryEntry,
} from "./history";

const isSameSnapshot = (snapshot: string, otherSnapshot: string) =>
  snapshot === otherSnapshot;

const record = (
  history: UndoHistoryState<string>,
  input: Partial<UndoHistoryRecordInput<string>> &
    Pick<UndoHistoryRecordInput<string>, "before" | "after">,
) =>
  recordUndoHistoryEntry(
    history,
    { source: "test", recordedAt: 0, ...input },
    isSameSnapshot,
  );

const recordChain = (snapshots: string[]) =>
  snapshots.slice(1).reduce(
    (history, after, index) =>
      record(history, {
        before: snapshots[index],
        after,
        recordedAt: index * 10_000,
      }),
    createUndoHistory<string>(),
  );

const getSnapshots = (history: UndoHistoryState<string>) => ({
  past: history.past.map((entry) => entry.snapshot),
  present: history.present?.snapshot,
  future: history.future.map((entry) => entry.snapshot),
});

describe("undo history", () => {
  it("has nothing to undo or redo when it is empty", () => {
    const history = createUndoHistory<string>();

    expect(canUndo(history)).toBe(false);
    expect(canRedo(history)).toBe(false);
    expect(undoUndoHistoryEntry(history)).toBe(history);
    expect(redoUndoHistoryEntry(history)).toBe(history);
  });

  it("records the state before the first change as the first step", () => {
    const history = record(createUndoHistory(), { before: "a", after: "b" });

    expect(getSnapshots(history)).toEqual({
      past: ["a"],
      present: "b",
      future: [],
    });
    expect(canUndo(history)).toBe(true);
  });

  it("undoes and redoes one step at a time", () => {
    const history = recordChain(["a", "b", "c"]);

    const undoneOnce = undoUndoHistoryEntry(history);
    expect(getSnapshots(undoneOnce)).toEqual({
      past: ["a"],
      present: "b",
      future: ["c"],
    });

    const undoneTwice = undoUndoHistoryEntry(undoneOnce);
    expect(getSnapshots(undoneTwice)).toEqual({
      past: [],
      present: "a",
      future: ["b", "c"],
    });
    expect(canUndo(undoneTwice)).toBe(false);
    expect(undoUndoHistoryEntry(undoneTwice)).toBe(undoneTwice);

    const redone = redoUndoHistoryEntry(undoneTwice);
    expect(getSnapshots(redone)).toEqual({
      past: ["a"],
      present: "b",
      future: ["c"],
    });
  });

  it("clears the redo steps on a new change", () => {
    const undone = undoUndoHistoryEntry(recordChain(["a", "b", "c"]));

    const history = record(undone, { before: "b", after: "d" });

    expect(getSnapshots(history)).toEqual({
      past: ["a", "b"],
      present: "d",
      future: [],
    });
    expect(canRedo(history)).toBe(false);
  });

  it("does not record a change that keeps the state", () => {
    const history = recordChain(["a", "b"]);

    expect(getSnapshots(record(history, { before: "b", after: "b" }))).toEqual(
      getSnapshots(history),
    );
  });

  it("keeps the redo steps when a change keeps the state", () => {
    const undone = undoUndoHistoryEntry(recordChain(["a", "b"]));

    const history = record(undone, { before: "a", after: "a" });

    expect(getSnapshots(history).future).toEqual(["b"]);
  });

  it("replaces a stale present step with the state before the change", () => {
    const history = record(recordChain(["a", "b"]), {
      before: "b-saved",
      after: "c",
    });

    expect(getSnapshots(history)).toEqual({
      past: ["a", "b-saved"],
      present: "c",
      future: [],
    });
  });

  it("merges quick changes with the same coalesce key into one step", () => {
    const first = record(createUndoHistory(), {
      before: "a",
      after: "b",
      coalesceKey: "slider",
      recordedAt: 0,
    });
    const second = record(first, {
      before: "b",
      after: "c",
      coalesceKey: "slider",
      recordedAt: UNDO_HISTORY_COALESCE_WINDOW_MS,
    });
    const third = record(second, {
      before: "c",
      after: "d",
      coalesceKey: "slider",
      recordedAt: UNDO_HISTORY_COALESCE_WINDOW_MS * 2,
    });

    expect(getSnapshots(third)).toEqual({
      past: ["a"],
      present: "d",
      future: [],
    });
  });

  it("does not merge changes with the same key after a pause", () => {
    const first = record(createUndoHistory(), {
      before: "a",
      after: "b",
      coalesceKey: "slider",
      recordedAt: 0,
    });
    const second = record(first, {
      before: "b",
      after: "c",
      coalesceKey: "slider",
      recordedAt: UNDO_HISTORY_COALESCE_WINDOW_MS + 1,
    });

    expect(getSnapshots(second).past).toEqual(["a", "b"]);
  });

  it("does not merge changes with different keys", () => {
    const first = record(createUndoHistory(), {
      before: "a",
      after: "b",
      coalesceKey: "slider",
    });
    const second = record(first, {
      before: "b",
      after: "c",
      coalesceKey: "checkbox",
    });
    const third = record(second, { before: "c", after: "d" });

    expect(getSnapshots(third).past).toEqual(["a", "b", "c"]);
  });

  it("keeps at most the maximum number of undo steps", () => {
    const snapshots = Array.from(
      { length: MAX_UNDO_HISTORY_ENTRIES + 5 },
      (_, index) => `s${index}`,
    );

    const history = recordChain(snapshots);

    expect(history.past).toHaveLength(MAX_UNDO_HISTORY_ENTRIES);
    expect(history.past[0].snapshot).toBe("s4");
    expect(history.present?.snapshot).toBe(snapshots.at(-1));
  });

  describe("extensions", () => {
    it("records a change of extension state with the same snapshot", () => {
      const history = record(createUndoHistory(), {
        before: "a",
        after: "a",
        extensions: { bar: "x or" },
      });

      expect(history.past).toHaveLength(1);
      expect(history.past[0].extensions).toEqual({});
      expect(history.present?.extensions).toEqual({ bar: "x or" });
    });

    it("restores each extension state step by step", () => {
      const first = record(createUndoHistory(), {
        before: "a",
        after: "a",
        extensions: { bar: "x or" },
      });
      const second = record(first, {
        before: "a",
        after: "a",
        extensions: { bar: "x or or" },
      });

      const undoneOnce = undoUndoHistoryEntry(second);
      expect(undoneOnce.present?.extensions).toEqual({ bar: "x or" });

      const undoneTwice = undoUndoHistoryEntry(undoneOnce);
      expect(undoneTwice.present?.extensions).toEqual({});
    });

    it("keeps the extension state on a change that does not list it", () => {
      const withExtension = record(createUndoHistory(), {
        before: "a",
        after: "a",
        extensions: { bar: "x" },
      });

      const history = record(withExtension, { before: "a", after: "b" });

      expect(history.present?.extensions).toEqual({ bar: "x" });
    });

    it("keeps the state of other extensions", () => {
      const withBar = record(createUndoHistory(), {
        before: "a",
        after: "a",
        extensions: { bar: "x" },
      });

      const history = record(withBar, {
        before: "a",
        after: "a",
        extensions: { other: 1 },
      });

      expect(history.present?.extensions).toEqual({ bar: "x", other: 1 });
    });
  });
});
