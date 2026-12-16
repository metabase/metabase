import { isCuratedFilterEnabled } from "metabase/common/moderation/utils";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";

import type { ModelFilterSettings } from "./types";

export const VERIFIED_MODELS_SETTING_KEY = "browse-filter-only-verified-models";

export const getDefaultModelFilters = (state: State): ModelFilterSettings => ({
  curated:
    isCuratedFilterEnabled() &&
    (getSetting(state, VERIFIED_MODELS_SETTING_KEY) ?? false),
});
