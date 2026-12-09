import { t } from "ttag";

import { useUserSetting } from "metabase/settings";

import { VerifiedToggle } from "../../components/VerifiedToggle";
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

  const handleVerifiedFilterChange = (verified: boolean) => {
    setMetricFilters({ ...metricFilters, verified });
    setUserSetting(verified);
  };

  const { verified } = metricFilters;

  return (
    <VerifiedToggle
      verified={verified}
      handleVerifiedFilterChange={handleVerifiedFilterChange}
      labelWhenOn={t`Show unverified metrics, too`}
      labelWhenOff={t`Only show verified metrics`}
    />
  );
};
