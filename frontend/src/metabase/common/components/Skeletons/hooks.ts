import { useCallback, useMemo } from "react";
import * as Yup from "yup";

import { getUserId } from "metabase/current-user";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { useSelector } from "metabase/redux";
import { useMaybeLocation } from "metabase/router";
import {
  type SkeletonMemoryStore,
  readSkeletonMemory,
  writeSkeletonMemory,
} from "metabase/utils/skeleton-memory";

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

const pageEmptinessSchema = Yup.object({ isEmpty: Yup.boolean().required() });

const PAGE_EMPTINESS_MEMORY: SkeletonMemoryStore<
  Yup.InferType<typeof pageEmptinessSchema>
> = {
  name: "page-emptiness",
  maxEntries: 200,
  schema: pageEmptinessSchema,
};

type UseRememberedEmptinessResult = {
  /** Whether the page was empty when last seen; undefined if never seen. */
  wasEmpty: boolean | undefined;
  /** Remembers whether the page is empty now, for the next visit. */
  rememberEmptiness: (isEmpty: boolean) => void;
};

/**
 * Remembers, per page and user, whether a page showed its empty state. Pages
 * whose empty state looks nothing like their loaded list use it to pick the
 * skeleton that matches what's about to appear.
 */
export function useRememberedEmptiness(
  memoryKey = "",
): UseRememberedEmptinessResult {
  const location = useMaybeLocation();
  const { remembered, remember } = useSkeletonMemory(
    PAGE_EMPTINESS_MEMORY,
    location ? `${location.pathname}#${memoryKey}` : null,
  );
  const rememberEmptiness = useCallback(
    (isEmpty: boolean) => remember({ isEmpty }),
    [remember],
  );

  return { wasEmpty: remembered?.isEmpty, rememberEmptiness };
}
