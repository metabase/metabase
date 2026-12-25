import { uuid } from "metabase/utils/uuid";
import type { UserId } from "metabase-types/api";

import {
  type DocumentBackup,
  type DocumentBackupBody,
  type DocumentBackupKey,
  removeBackup,
  writeBackup,
} from "./backup-store";

export const AUTOSAVE_DELAY_MS = 2000;

export interface DocumentDraft {
  title: string;
  baseUpdatedAt: string | null;
  body: DocumentBackupBody;
}

/**
 * - `dirty`: the editor holds unsaved changes.
 * - `clean`: the editor shows the saved document.
 * - `unavailable`: the editor cannot be read at this time.
 */
export type DocumentDraftState =
  | { status: "dirty"; draft: DocumentDraft }
  | { status: "clean" }
  | { status: "unavailable" };

export interface DocumentAutosaveSession {
  /** Changes when a new period of editing starts. */
  getId: () => string;
  /** Calls `listener` when the id changes. Returns the unsubscribe function. */
  subscribe: (listener: () => void) => () => void;
  /** Sets the function that reads the current state of the editor. */
  setDraftSource: (getDraftState: () => DocumentDraftState) => void;
  /** Tells the session that the user changed the document. A write follows after a delay. */
  notifyChange: () => void;
  /**
   * Does the pending write immediately. Writes the backup when the editor is
   * dirty. When the editor is clean, deletes the backup, but only if this
   * session wrote it: a backup of an earlier session stays until the user
   * changes the document.
   */
  flush: () => void;
  /** Deletes the backup. Call it after the document is saved. */
  discard: () => void;
  /**
   * Makes `backup` the backup of this session. Call it when the user restores
   * the backup of an earlier session.
   */
  adopt: (backup: DocumentBackup) => void;
  /**
   * Does the pending write, then starts a new period of editing. The backup
   * stays in the store as the backup of an earlier session.
   */
  seal: () => void;
}

interface AutosaveSessionOptions {
  userId: UserId;
  documentKey: DocumentBackupKey;
}

/** Keeps the backup of one document up to date while the user edits it. */
export function createDocumentAutosaveSession({
  userId,
  documentKey,
}: AutosaveSessionOptions): DocumentAutosaveSession {
  const listeners = new Set<() => void>();
  let sessionId = uuid();
  let hasOwnBackup = false;
  let timer: ReturnType<typeof setTimeout> | null = null;
  let hasPendingChange = false;
  let getDraftState: () => DocumentDraftState = () => ({
    status: "unavailable",
  });

  const cancelTimer = () => {
    if (timer !== null) {
      clearTimeout(timer);
      timer = null;
    }
  };

  const flush = () => {
    cancelTimer();
    if (!hasPendingChange) {
      return;
    }
    const state = getDraftState();
    if (state.status === "unavailable") {
      return;
    }
    hasPendingChange = false;
    if (state.status === "clean") {
      if (hasOwnBackup) {
        removeBackup(userId, documentKey);
        hasOwnBackup = false;
      }
      return;
    }
    if (writeBackup(userId, documentKey, { sessionId, ...state.draft })) {
      hasOwnBackup = true;
    }
  };

  return {
    getId: () => sessionId,
    subscribe: (listener) => {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
    setDraftSource: (source) => {
      getDraftState = source;
    },
    notifyChange: () => {
      hasPendingChange = true;
      if (timer === null) {
        timer = setTimeout(flush, AUTOSAVE_DELAY_MS);
      }
    },
    flush,
    discard: () => {
      cancelTimer();
      hasPendingChange = false;
      hasOwnBackup = false;
      removeBackup(userId, documentKey);
    },
    adopt: ({ title, baseUpdatedAt, body }) => {
      const backup = { sessionId, title, baseUpdatedAt, body };
      if (writeBackup(userId, documentKey, backup)) {
        hasOwnBackup = true;
      }
    },
    seal: () => {
      flush();
      sessionId = uuid();
      hasOwnBackup = false;
      listeners.forEach((listener) => listener());
    },
  };
}
