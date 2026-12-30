import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import {
  getUserIsAdmin,
  getUserIsEntitledAnalyst,
} from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { isWithinIframe } from "metabase/utils/iframe";

// Must be in sync with api/check-data-studio-access in src/metabase/api/common.clj
export function canAccessDataStudio(state: State) {
  if (isWithinIframe()) {
    return false;
  }
  return getUserIsAdmin(state) || getUserIsEntitledAnalyst(state);
}

export const getUserCanWriteSegments = (
  state: State,
  isTablePublished: boolean,
) => {
  if (!getUserIsAdmin(state) && !getUserIsEntitledAnalyst(state)) {
    return false;
  }

  const isRemoteSyncReadOnly = getIsCurrentWorktreeReadOnly(state);

  return !isRemoteSyncReadOnly || !isTablePublished;
};

export const getUserCanWriteMeasures = (
  state: State,
  isTablePublished: boolean,
) => {
  if (!getUserIsAdmin(state) && !getUserIsEntitledAnalyst(state)) {
    return false;
  }

  const isRemoteSyncReadOnly = getIsCurrentWorktreeReadOnly(state);

  return !isRemoteSyncReadOnly || !isTablePublished;
};

export const canAccessModelActionsMigration = (state: State): boolean =>
  canAccessDataStudio(state) && getUserIsAdmin(state);

export const canConvertModelActions = (state: State): boolean =>
  canAccessModelActionsMigration(state) && !getIsCurrentWorktreeReadOnly(state);
