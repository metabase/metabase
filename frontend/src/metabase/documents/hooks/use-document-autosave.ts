import type { EditorEvents } from "@tiptap/core";
import type { Editor as TiptapEditor } from "@tiptap/react";
import { useCallback, useEffect, useMemo, useSyncExternalStore } from "react";
import { useLatest } from "react-use";

import { getUserId } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import type { UserId } from "metabase-types/api";

import {
  type DocumentAutosaveSession,
  type DocumentDraftState,
  createDocumentAutosaveSession,
} from "../autosave/autosave-session";
import {
  type DocumentBackup,
  type DocumentBackupKey,
  pruneBackups,
  readBackup,
  removeBackup,
  subscribeToBackups,
} from "../autosave/backup-store";
import { getDraftCards } from "../selectors";

const subscribeToNothing = () => () => undefined;

export interface DocumentAutosave {
  userId: UserId;
  session: DocumentAutosaveSession;
}

/**
 * Creates an autosave session for one document of the current user. Returns `null` when there is no user or no document.
 */
export function useDocumentAutosave(
  documentKey: DocumentBackupKey | undefined,
): DocumentAutosave | null {
  const userId = useSelector(getUserId);

  const autosave = useMemo(() => {
    if (userId === undefined || documentKey === undefined) {
      return null;
    }
    const session = createDocumentAutosaveSession({ userId, documentKey });
    return { userId, session };
  }, [userId, documentKey]);

  useEffect(() => {
    if (userId !== undefined) {
      pruneBackups(userId);
    }
  }, [userId]);

  return autosave;
}

/**
 * Returns the backup that the user can restore: unsaved changes that an
 * earlier session made to the version of the document that is open now.
 * Deletes a backup of another version of the document.
 *
 * `baseUpdatedAt` is `updated_at` of the open document, `null` for a document
 * that was never saved, and `undefined` while the document loads.
 */
export function useRestorableDocumentBackup(
  autosave: DocumentAutosave | null,
  documentKey: DocumentBackupKey | undefined,
  baseUpdatedAt: string | null | undefined,
): DocumentBackup | null {
  const userId = autosave?.userId;
  const session = autosave?.session;
  const subscribe = useCallback(
    (listener: () => void) =>
      userId === undefined
        ? subscribeToNothing()
        : subscribeToBackups(userId, listener),
    [userId],
  );
  const backup = useSyncExternalStore(subscribe, () =>
    userId !== undefined && documentKey !== undefined
      ? readBackup(userId, documentKey)
      : null,
  );
  const sessionId = useSyncExternalStore(
    session?.subscribe ?? subscribeToNothing,
    () => session?.getId(),
  );
  const isOutdated =
    backup !== null &&
    baseUpdatedAt !== undefined &&
    backup.baseUpdatedAt !== baseUpdatedAt;

  useEffect(() => {
    if (isOutdated && userId !== undefined && documentKey !== undefined) {
      removeBackup(userId, documentKey);
    }
  }, [isOutdated, userId, documentKey]);

  if (
    backup === null ||
    baseUpdatedAt === undefined ||
    isOutdated ||
    backup.sessionId === sessionId
  ) {
    return null;
  }
  return backup;
}

interface UseDocumentAutosaveTrackingParams {
  session: DocumentAutosaveSession | undefined;
  editor: TiptapEditor | null;
  /** Reads the current state of the editor. It can change on each render. */
  getDraftState: () => DocumentDraftState;
}

/**
 * Feeds the autosave session: schedules a write when the user changes the body
 * or a chart, and writes immediately when the page is hidden or the editor
 * unmounts, because unsaved changes can be lost at these times.
 */
export function useDocumentAutosaveTracking({
  session,
  editor,
  getDraftState,
}: UseDocumentAutosaveTrackingParams) {
  const draftCards = useSelector(getDraftCards);
  const getDraftStateRef = useLatest(getDraftState);

  useEffect(() => {
    if (!session) {
      return;
    }
    session.setDraftSource(() => getDraftStateRef.current());

    const handlePageHide = () => session.flush();
    const handleVisibilityChange = () => {
      if (document.visibilityState === "hidden") {
        session.flush();
      }
    };
    window.addEventListener("pagehide", handlePageHide);
    document.addEventListener("visibilitychange", handleVisibilityChange);

    return () => {
      window.removeEventListener("pagehide", handlePageHide);
      document.removeEventListener("visibilitychange", handleVisibilityChange);
      session.flush();
    };
  }, [session, getDraftStateRef]);

  useEffect(() => {
    if (!session || !editor) {
      return;
    }
    const handleUpdate = ({ transaction }: EditorEvents["update"]) => {
      // Content that the server sent is loaded without an undo step. It is not a change by the user.
      if (
        transaction.docChanged &&
        transaction.getMeta("addToHistory") !== false
      ) {
        session.notifyChange();
      }
    };
    editor.on("update", handleUpdate);
    return () => {
      editor.off("update", handleUpdate);
    };
  }, [session, editor]);

  useEffect(() => {
    if (session && Object.keys(draftCards).length > 0) {
      session.notifyChange();
    }
  }, [session, draftCards]);
}
