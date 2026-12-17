export const MAX_UNDO_HISTORY_ENTRIES = 100;
export const UNDO_HISTORY_COALESCE_WINDOW_MS = 500;

/** State that editors keep outside the snapshot, keyed by the editor's name. */
export type UndoHistoryExtensions = Record<string, unknown>;

export type UndoHistoryEntry<S> = {
  snapshot: S;
  extensions: UndoHistoryExtensions;
  source: string;
  coalesceKey?: string;
  recordedAt: number;
};

export type UndoHistoryState<S> = {
  past: UndoHistoryEntry<S>[];
  present: UndoHistoryEntry<S> | null;
  future: UndoHistoryEntry<S>[];
};

export type UndoHistoryRecordInput<S> = {
  /** The state before the change. Undo returns to it, unless the change merges into the previous entry (`coalesceKey`). */
  before: S;
  after: S;
  source: string;
  /** Changes with the same key make one entry while each comes within `UNDO_HISTORY_COALESCE_WINDOW_MS` of the one before. */
  coalesceKey?: string;
  /** Extension state to change. Extensions that are not listed keep their state. */
  extensions?: UndoHistoryExtensions;
  recordedAt: number;
};

export type IsSameSnapshot<S> = (snapshot: S, otherSnapshot: S) => boolean;

export const createUndoHistory = <S>(): UndoHistoryState<S> => ({
  past: [],
  present: null,
  future: [],
});

export const canUndo = <S>(history: UndoHistoryState<S>) =>
  history.past.length > 0;

export const canRedo = <S>(history: UndoHistoryState<S>) =>
  history.future.length > 0;

const isSameEntry = <S>(
  entry: UndoHistoryEntry<S>,
  otherEntry: UndoHistoryEntry<S>,
  isSameSnapshot: IsSameSnapshot<S>,
) =>
  isSameSnapshot(entry.snapshot, otherEntry.snapshot) &&
  areSameExtensions(entry.extensions, otherEntry.extensions);

const areSameExtensions = (
  extensions: UndoHistoryExtensions,
  otherExtensions: UndoHistoryExtensions,
) => {
  const names = new Set([
    ...Object.keys(extensions),
    ...Object.keys(otherExtensions),
  ]);
  return [...names].every((name) =>
    Object.is(extensions[name], otherExtensions[name]),
  );
};

/**
 * Adds the change from `before` to `after` to the history, and clears the redo steps.
 *
 * When the page changed without a record after the last recorded entry (for example a save),
 * `before` replaces that entry. Then undo returns to the state that the user saw.
 * When `after` equals `before` and `input.extensions` changes no extension state, no step is
 * added and the redo steps stay.
 */
export function recordUndoHistoryEntry<S>(
  history: UndoHistoryState<S>,
  input: UndoHistoryRecordInput<S>,
  isSameSnapshot: IsSameSnapshot<S>,
): UndoHistoryState<S> {
  const { present } = history;
  const isPresentCurrent =
    present != null && isSameSnapshot(present.snapshot, input.before);
  const presentEntry: UndoHistoryEntry<S> =
    present != null && isPresentCurrent
      ? present
      : {
          snapshot: input.before,
          extensions: present?.extensions ?? {},
          source: present?.source ?? input.source,
          recordedAt: input.recordedAt,
        };
  const nextEntry: UndoHistoryEntry<S> = {
    snapshot: input.after,
    extensions: { ...presentEntry.extensions, ...input.extensions },
    source: input.source,
    coalesceKey: input.coalesceKey,
    recordedAt: input.recordedAt,
  };

  if (isSameEntry(presentEntry, nextEntry, isSameSnapshot)) {
    return { ...history, present: presentEntry };
  }

  const isCoalesced =
    isPresentCurrent &&
    input.coalesceKey !== undefined &&
    presentEntry.coalesceKey === input.coalesceKey &&
    input.recordedAt - presentEntry.recordedAt <=
      UNDO_HISTORY_COALESCE_WINDOW_MS;

  if (isCoalesced) {
    return { past: history.past, present: nextEntry, future: [] };
  }

  return {
    past: [...history.past, presentEntry].slice(-MAX_UNDO_HISTORY_ENTRIES),
    present: nextEntry,
    future: [],
  };
}

/** Moves one step back. The new `present` is the entry to restore. */
export function undoUndoHistoryEntry<S>(
  history: UndoHistoryState<S>,
): UndoHistoryState<S> {
  const previous = history.past.at(-1);
  if (previous === undefined || history.present == null) {
    return history;
  }
  return {
    past: history.past.slice(0, -1),
    present: previous,
    future: [history.present, ...history.future],
  };
}

/** Moves one step forward. The new `present` is the entry to restore. */
export function redoUndoHistoryEntry<S>(
  history: UndoHistoryState<S>,
): UndoHistoryState<S> {
  const [next, ...future] = history.future;
  if (next === undefined || history.present == null) {
    return history;
  }
  return {
    past: [...history.past, history.present],
    present: next,
    future,
  };
}
