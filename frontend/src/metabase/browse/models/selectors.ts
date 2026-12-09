import { getIsContentVerificationEnabled } from "metabase/common/moderation/selectors";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";

import type { ModelFilterSettings } from "./types";

export const VERIFIED_MODELS_SETTING_KEY = "browse-filter-only-verified-models";

export const getDefaultModelFilters = (state: State): ModelFilterSettings => ({
  verified:
    getIsContentVerificationEnabled(state) &&
    (getSetting(state, VERIFIED_MODELS_SETTING_KEY) ?? false),
});
