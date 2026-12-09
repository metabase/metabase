import { t } from "ttag";

import { useUserSetting } from "metabase/settings";

import { CuratedToggle } from "../../components/CuratedToggle";
import { VERIFIED_METRICS_SETTING_KEY } from "../selectors";
import type { MetricFilterSettings } from "../types";

type MetricFilterControlsProps = {
  metricFilters: MetricFilterSettings;
  setMetricFilters: (settings: MetricFilterSettings) => void;
};

export const MetricFilterControls = ({
  metricFilters,
  setMetricFilters,
}: MetricFilterControlsProps) => {
  const [_userSetting, setUserSetting] = useUserSetting(
    VERIFIED_METRICS_SETTING_KEY,
  );

  const handleCuratedFilterChange = (curated: boolean) => {
    setMetricFilters({ ...metricFilters, curated });
    setUserSetting(curated);
  };

  return (
    <CuratedToggle
      labelWhenOn={t`Show all metrics`}
      labelWhenOff={t`Only show verified or curated metrics`}
      curated={metricFilters.curated}
      onChange={handleCuratedFilterChange}
    />
  );
};
