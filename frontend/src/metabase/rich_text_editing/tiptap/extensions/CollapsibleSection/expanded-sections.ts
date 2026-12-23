import { useSyncExternalStore } from "react";

export const EXPANDED_SECTIONS_STORAGE_KEY =
  "metabase.documents.expanded-sections";

// The list has no owner that removes the ids of deleted sections, so it has a limit.
export const MAX_EXPANDED_SECTIONS = 500;

const listeners = new Set<() => void>();
let expandedIds: Set<string> | null = null;

function readStoredIds(): string[] {
  try {
    const parsed: unknown = JSON.parse(
      window.localStorage.getItem(EXPANDED_SECTIONS_STORAGE_KEY) ?? "[]",
    );
    return Array.isArray(parsed)
      ? parsed.filter((id): id is string => typeof id === "string")
      : [];
  } catch {
    return [];
  }
}

function getExpandedIds(): Set<string> {
  expandedIds ??= new Set(readStoredIds());
  return expandedIds;
}

function handleStorage(event: StorageEvent) {
  if (event.key === null || event.key === EXPANDED_SECTIONS_STORAGE_KEY) {
    expandedIds = null;
    listeners.forEach((listener) => listener());
  }
}

function subscribe(listener: () => void) {
  if (listeners.size === 0) {
    window.addEventListener("storage", handleStorage);
  }
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
    if (listeners.size === 0) {
      window.removeEventListener("storage", handleStorage);
    }
  };
}

export function isSectionExpanded(sectionId: string): boolean {
  return getExpandedIds().has(sectionId);
}

/**
 * Records in this browser that the current user expanded or collapsed a
 * section. The document does not change.
 */
export function setSectionExpanded(sectionId: string, isExpanded: boolean) {
  const ids = getExpandedIds();
  if (ids.has(sectionId) === isExpanded) {
    return;
  }
  if (isExpanded) {
    ids.add(sectionId);
  } else {
    ids.delete(sectionId);
  }
  // A set keeps the order of insertion, so the oldest ids are first.
  const kept = [...ids].slice(-MAX_EXPANDED_SECTIONS);
  expandedIds = new Set(kept);
  try {
    window.localStorage.setItem(
      EXPANDED_SECTIONS_STORAGE_KEY,
      JSON.stringify(kept),
    );
  } catch {
    // Without storage, the state stays for this page load only.
  }
  listeners.forEach((listener) => listener());
}

/** Forgets the state that is in memory. For tests that clear the storage. */
export function resetExpandedSections() {
  expandedIds = null;
}

export function useIsSectionExpanded(sectionId: string): boolean {
  return useSyncExternalStore(subscribe, () => isSectionExpanded(sectionId));
}
