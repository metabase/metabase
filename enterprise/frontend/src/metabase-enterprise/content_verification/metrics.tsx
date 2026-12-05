import { useCallback } from "react";
import { t } from "ttag";

import type {
  MetricFilterControlsProps,
  MetricFilterSettings,
} from "metabase/browse/metrics";
import type { State } from "metabase/redux/store";
import { getSetting, useUserSetting } from "metabase/settings";

import { CuratedToggle } from "./CuratedFilter/CuratedToggle";

const USER_SETTING_KEY = "browse-filter-only-verified-metrics";

export function getDefaultMetricFilters(state: State): MetricFilterSettings {
  return {
    curated: getSetting(state, USER_SETTING_KEY) ?? false,
  };
}

/**
 * This was originally designed to support multiple filters but it currently
 * just supports one.
 *
 * The "Browse models" page has a similar component
 */
export const MetricFilterControls = ({
  metricFilters,
  setMetricFilters,
}: MetricFilterControlsProps) => {
  const [_userSetting, setUserSetting] = useUserSetting(USER_SETTING_KEY);

  const handleCuratedFilterChange = useCallback(
    function (curated: boolean) {
      setMetricFilters({ ...metricFilters, curated });
      setUserSetting(curated);
    },
    [metricFilters, setMetricFilters, setUserSetting],
  );

  const { curated } = metricFilters;

  return (
    <CuratedToggle
      curated={curated}
      handleCuratedFilterChange={handleCuratedFilterChange}
      labelWhenOn={t`Show uncurated metrics, too`}
      labelWhenOff={t`Only show curated metrics`}
    />
  );
};
