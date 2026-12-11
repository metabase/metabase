import { isCuratedFilterEnabled } from "metabase/common/moderation/utils";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";

import type { MetricFilterSettings } from "./types";

export const VERIFIED_METRICS_SETTING_KEY =
  "browse-filter-only-verified-metrics";

export const getDefaultMetricFilters = (
  state: State,
): MetricFilterSettings => ({
  curated:
    isCuratedFilterEnabled() &&
    (getSetting(state, VERIFIED_METRICS_SETTING_KEY) ?? false),
});
