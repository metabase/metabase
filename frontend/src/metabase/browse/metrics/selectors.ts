import { isContentVerificationEnabled } from "metabase/common/moderation/utils";
import type { MetricFilterSettings } from "metabase/plugins";
import type { State } from "metabase/redux/store";
import { getSetting } from "metabase/settings";

export const VERIFIED_METRICS_SETTING_KEY =
  "browse-filter-only-verified-metrics";

export const getDefaultMetricFilters = (
  state: State,
): MetricFilterSettings => ({
  verified:
    isContentVerificationEnabled() &&
    (getSetting(state, VERIFIED_METRICS_SETTING_KEY) ?? false),
});
