import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import type { State } from "metabase/redux/store";

export const canAccessTableRemappings = getUserIsAdmin;

export const canCreateTableRemappings = (state: State) =>
  getUserIsAdmin(state) && !getIsDefaultWorktree(state);

export const canDeleteTableRemappings = getUserIsAdmin;
