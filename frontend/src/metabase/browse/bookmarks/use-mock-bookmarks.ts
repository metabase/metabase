import { useCallback, useEffect, useMemo, useState } from "react";
import { t } from "ttag";

import type { BookmarkId } from "metabase-types/api";

import { MOCK_BOOKMARKS } from "./mock-bookmarks";
import type { BookmarkListItem, MockScenario } from "./types";

const MOCK_LOAD_DELAY_MS = 900;

interface UseMockBookmarksResult {
  bookmarks: BookmarkListItem[];
  isLoading: boolean;
  error: unknown;
  removeBookmark: (id: BookmarkId) => void;
  restoreBookmark: (id: BookmarkId) => void;
}

// PROTOTYPE: mocked
/**
 * Stands in for the bookmarks list query and the delete-bookmark mutation.
 * `bookmarks` is empty until the simulated load settles; removing and
 * restoring only change local state.
 */
export function useMockBookmarks(
  scenario: MockScenario,
): UseMockBookmarksResult {
  const [settledScenario, setSettledScenario] = useState<MockScenario | null>(
    null,
  );
  const [removedIds, setRemovedIds] = useState<ReadonlySet<BookmarkId>>(
    () => new Set(),
  );

  useEffect(() => {
    const timeoutId = setTimeout(
      () => setSettledScenario(scenario),
      MOCK_LOAD_DELAY_MS,
    );
    return () => clearTimeout(timeoutId);
  }, [scenario]);

  const isLoading = settledScenario !== scenario;

  const bookmarks = useMemo(
    () =>
      isLoading || scenario !== "populated"
        ? []
        : MOCK_BOOKMARKS.filter((bookmark) => !removedIds.has(bookmark.id)),
    [isLoading, scenario, removedIds],
  );

  const error = useMemo(
    () =>
      !isLoading && scenario === "error"
        ? {
            status: 500,
            data: {
              message: t`We couldn't load your bookmarks. Refresh the page to try again.`,
            },
          }
        : undefined,
    [isLoading, scenario],
  );

  const removeBookmark = useCallback((id: BookmarkId) => {
    setRemovedIds((ids) => new Set(ids).add(id));
  }, []);

  const restoreBookmark = useCallback((id: BookmarkId) => {
    setRemovedIds((ids) => {
      const nextIds = new Set(ids);
      nextIds.delete(id);
      return nextIds;
    });
  }, []);

  return { bookmarks, isLoading, error, removeBookmark, restoreBookmark };
}
