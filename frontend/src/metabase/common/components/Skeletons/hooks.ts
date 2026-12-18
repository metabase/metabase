import { useCallback, useMemo } from "react";

import { getUserId } from "metabase/current-user";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { useSelector } from "metabase/redux";

import type { SkeletonMemoryStore } from "./types";
import { readSkeletonMemory, writeSkeletonMemory } from "./utils";

type UseSkeletonMemoryResult<T> = {
  /** What was remembered when the caller mounted, if anything. */
  remembered: T | undefined;
  /** Remembers `value` for the next visit. */
  remember: (value: T) => void;
};

/**
 * Lets a skeleton draw a page as it last looked: reads what `store` remembers
 * under `entryId`, and returns a callback to remember it anew.
 *
 * Memory is kept per user, in this browser. Nothing is remembered without a
 * signed-in user (public and static embeds) or inside the embedding SDK, whose
 * storage belongs to the host app.
 */
export function useSkeletonMemory<T>(
  store: SkeletonMemoryStore<T>,
  entryId: string | number | null | undefined,
): UseSkeletonMemoryResult<T> {
  const userId = useSelector(getUserId);
  const memoryUserId = isEmbeddingSdk() ? undefined : userId;
  const memoryEntryId = entryId == null ? undefined : String(entryId);

  const remembered = useMemo(
    () =>
      memoryUserId != null && memoryEntryId != null
        ? readSkeletonMemory(store, memoryUserId, memoryEntryId)
        : undefined,
    [store, memoryUserId, memoryEntryId],
  );

  const remember = useCallback(
    (value: T) => {
      if (memoryUserId != null && memoryEntryId != null) {
        writeSkeletonMemory(store, memoryUserId, memoryEntryId, value);
      }
    },
    [store, memoryUserId, memoryEntryId],
  );

  return { remembered, remember };
}
