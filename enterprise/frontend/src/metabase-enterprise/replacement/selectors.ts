import {
  getIsCurrentWorktreeReadOnly,
  getIsDefaultWorktree,
} from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";
import { hasTransformsPermission } from "metabase/transforms/selectors";

export const getAreTransformsReadOnly = (state: State): boolean =>
  getIsCurrentWorktreeReadOnly(state) &&
  Boolean(getSetting(state, "git-sync-transforms"));

export const canConvertModelsToTransforms = (state: State): boolean =>
  getUserIsAdmin(state) &&
  hasTransformsPermission(state) &&
  getIsDefaultWorktree(state) &&
  !getAreTransformsReadOnly(state);
