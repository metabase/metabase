import type { JSONContent } from "@tiptap/core";

import type { Card, CardId, DocumentId, UserId } from "metabase-types/api";
import { isRecord } from "metabase-types/guards";

export const BACKUP_STORAGE_PREFIX = "metabase.documents.backup.v1";

export const MAX_BACKUPS_PER_USER = 20;
export const MAX_BACKUP_AGE_MS = 14 * 24 * 60 * 60 * 1000;
// localStorage holds about 5 million characters for one origin, and the app
// shares it with other features.
export const MAX_BACKUP_SIZE = 1_000_000;
export const MAX_TOTAL_BACKUP_SIZE = 3_000_000;

/** Documents that were never saved share one key, because they have no id. */
export type DocumentBackupKey = DocumentId | "new";

export interface DocumentBackupBody {
  document: JSONContent;
  /** Unsaved charts that `document` refers to by their negative draft id. */
  draftCards: Record<number, Card>;
  draftCardOriginalIds: Record<number, CardId>;
}

export interface DocumentBackup {
  /** The editing session that wrote the backup. */
  sessionId: string;
  title: string;
  /** Time of the write, in milliseconds since the epoch. */
  savedAt: number;
  /**
   * `updated_at` of the document that the user edited when the backup was
   * made. `null` for a document that was never saved.
   */
  baseUpdatedAt: string | null;
  body: DocumentBackupBody;
}

export type DocumentBackupInput = Omit<DocumentBackup, "savedAt">;

export interface DocumentBackupStore {
  /**
   * The backup of one document, or `null` when there is none or it is
   * damaged. The object is stable until the stored data changes.
   */
  read: (documentKey: DocumentBackupKey) => DocumentBackup | null;
  /**
   * Creates or replaces the backup of one document. Returns `false` when the
   * backup could not be stored (no storage, backup too large, no space left).
   */
  write: (
    documentKey: DocumentBackupKey,
    input: DocumentBackupInput,
  ) => boolean;
  remove: (documentKey: DocumentBackupKey) => void;
  /** Deletes damaged backups, expired backups and backups over the limits. */
  prune: () => void;
  /** Calls `listener` after a change in this tab or in another tab. Returns the unsubscribe function. */
  subscribe: (listener: () => void) => () => void;
}

interface BackupStoreOptions {
  userId: UserId;
  /** `null` when the browser gives no storage. */
  storage?: Storage | null;
  now?: () => number;
}

export function getBrowserStorage(): Storage | null {
  try {
    return typeof window === "undefined" ? null : window.localStorage;
  } catch {
    return null;
  }
}

function isCardRecord(value: unknown): value is Record<number, Card> {
  return (
    isRecord(value) &&
    Object.values(value).every(
      (card) => isRecord(card) && typeof card.id === "number",
    )
  );
}

function isCardIdRecord(value: unknown): value is Record<number, CardId> {
  return (
    isRecord(value) &&
    Object.values(value).every((cardId) => typeof cardId === "number")
  );
}

function isBackupBody(value: unknown): value is DocumentBackupBody {
  return (
    isRecord(value) &&
    isRecord(value.document) &&
    value.document.type === "doc" &&
    isCardRecord(value.draftCards) &&
    isCardIdRecord(value.draftCardOriginalIds)
  );
}

function isBackup(value: unknown): value is DocumentBackup {
  return (
    isRecord(value) &&
    typeof value.sessionId === "string" &&
    typeof value.title === "string" &&
    typeof value.savedAt === "number" &&
    (value.baseUpdatedAt === null || typeof value.baseUpdatedAt === "string") &&
    isBackupBody(value.body)
  );
}

function parseBackup(raw: string | null): DocumentBackup | null {
  if (raw === null) {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(raw);
    return isBackup(parsed) ? parsed : null;
  } catch {
    return null;
  }
}

interface StoredEntry {
  storageKey: string;
  size: number;
  /** `null` for a damaged backup. */
  savedAt: number | null;
}

/**
 * Returns the storage keys of the entries to delete: damaged entries, expired
 * entries, and the oldest entries over the limits.
 */
export function getEntriesToPrune(entries: StoredEntry[], now: number) {
  const newestFirst = [...entries].sort(
    (a, b) => (b.savedAt ?? 0) - (a.savedAt ?? 0),
  );
  const toPrune: string[] = [];
  let keptCount = 0;
  let keptSize = 0;

  for (const { storageKey, size, savedAt } of newestFirst) {
    const isAllowed =
      savedAt !== null &&
      now - savedAt <= MAX_BACKUP_AGE_MS &&
      keptCount < MAX_BACKUPS_PER_USER &&
      keptSize + size <= MAX_TOTAL_BACKUP_SIZE;

    if (isAllowed) {
      keptCount += 1;
      keptSize += size;
    } else {
      toPrune.push(storageKey);
    }
  }

  return toPrune;
}

export function createDocumentBackupStore({
  userId,
  storage = getBrowserStorage(),
  now = Date.now,
}: BackupStoreOptions): DocumentBackupStore {
  const userPrefix = `${BACKUP_STORAGE_PREFIX}.${userId}.`;
  const getStorageKey = (documentKey: DocumentBackupKey) =>
    `${userPrefix}${documentKey}`;

  const listeners = new Set<() => void>();
  const cache = new Map<
    string,
    { raw: string | null; backup: DocumentBackup | null }
  >();

  const getItem = (key: string): string | null => {
    try {
      return storage?.getItem(key) ?? null;
    } catch {
      return null;
    }
  };

  const setItem = (key: string, value: string): boolean => {
    if (!storage) {
      return false;
    }
    try {
      storage.setItem(key, value);
      return true;
    } catch {
      return false;
    }
  };

  const removeItem = (key: string) => {
    try {
      storage?.removeItem(key);
    } catch {
      // Storage that fails to delete also fails to read, so nothing is left to do.
    }
  };

  const notify = () => listeners.forEach((listener) => listener());

  const listEntries = (): StoredEntry[] => {
    if (!storage) {
      return [];
    }
    try {
      return Array.from({ length: storage.length }, (_item, i) =>
        storage.key(i),
      )
        .filter(
          (key): key is string => key !== null && key.startsWith(userPrefix),
        )
        .map((storageKey) => {
          const raw = getItem(storageKey);
          return {
            storageKey,
            size: raw?.length ?? 0,
            savedAt: parseBackup(raw)?.savedAt ?? null,
          };
        });
    } catch {
      return [];
    }
  };

  const read: DocumentBackupStore["read"] = (documentKey) => {
    const storageKey = getStorageKey(documentKey);
    const raw = getItem(storageKey);
    const cached = cache.get(storageKey);
    if (cached && cached.raw === raw) {
      return cached.backup;
    }
    const backup = parseBackup(raw);
    cache.set(storageKey, { raw, backup });
    return backup;
  };

  const write: DocumentBackupStore["write"] = (documentKey, input) => {
    if (!storage) {
      return false;
    }
    const storageKey = getStorageKey(documentKey);
    const backup: DocumentBackup = { ...input, savedAt: now() };
    const serialized = JSON.stringify(backup);
    if (serialized.length > MAX_BACKUP_SIZE) {
      return false;
    }

    let isStored = setItem(storageKey, serialized);
    if (!isStored) {
      // The storage is full. Delete the backups of other documents, oldest first.
      const oldestFirst = listEntries()
        .filter((entry) => entry.storageKey !== storageKey)
        .sort((a, b) => (a.savedAt ?? 0) - (b.savedAt ?? 0));
      for (const entry of oldestFirst) {
        removeItem(entry.storageKey);
        isStored = setItem(storageKey, serialized);
        if (isStored) {
          break;
        }
      }
    }
    notify();
    return isStored;
  };

  const remove: DocumentBackupStore["remove"] = (documentKey) => {
    const storageKey = getStorageKey(documentKey);
    if (getItem(storageKey) !== null) {
      removeItem(storageKey);
      notify();
    }
  };

  const prune: DocumentBackupStore["prune"] = () => {
    const toPrune = getEntriesToPrune(listEntries(), now());
    if (toPrune.length > 0) {
      toPrune.forEach(removeItem);
      notify();
    }
  };

  const subscribe: DocumentBackupStore["subscribe"] = (listener) => {
    const handleStorage = (event: StorageEvent) => {
      if (event.key === null || event.key.startsWith(userPrefix)) {
        listener();
      }
    };
    listeners.add(listener);
    window.addEventListener("storage", handleStorage);
    return () => {
      listeners.delete(listener);
      window.removeEventListener("storage", handleStorage);
    };
  };

  return { read, write, remove, prune, subscribe };
}
