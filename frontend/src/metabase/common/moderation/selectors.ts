import type { State } from "metabase/redux/store";
import { getIsRemoteSyncEnabled } from "metabase/settings";

import { isContentVerificationEnabled } from "./utils";

export const getIsContentVerificationEnabled = (state: State): boolean =>
  isContentVerificationEnabled({
    isRemoteSyncEnabled: getIsRemoteSyncEnabled(state),
  });
