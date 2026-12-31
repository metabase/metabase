import { useState } from "react";

import { skipToken, useGetTransformQuery } from "metabase/api";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import type { Transform } from "metabase-types/api";

import { POLLING_INTERVAL } from "../constants";
import {
  isTransformCanceling,
  isTransformRunning,
  isTransformSyncing,
} from "../utils";

// A run in a non-default worktree writes to a replacement table, which is never synced.
const isPollingNeeded = (
  transform: Transform | undefined,
  isDefaultWorktree: boolean,
) =>
  transform != null &&
  (isTransformRunning(transform) ||
    isTransformCanceling(transform) ||
    (isDefaultWorktree && isTransformSyncing(transform)));

export const useTransformWithPolling = (transformId: number | undefined) => {
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const [isPolling, setIsPolling] = useState(false);

  const {
    data: transform,
    isLoading,
    error,
  } = useGetTransformQuery(transformId ?? skipToken, {
    pollingInterval: isPolling ? POLLING_INTERVAL : undefined,
  });

  const shouldPoll = isPollingNeeded(transform, isDefaultWorktree);
  if (isPolling !== shouldPoll) {
    setIsPolling(shouldPoll);
  }

  return { transform, isLoading, error };
};
