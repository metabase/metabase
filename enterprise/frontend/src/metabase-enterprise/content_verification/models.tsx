import { useCallback } from "react";
import { t } from "ttag";

import type {
  ModelFilterControlsProps,
  ModelFilterSettings,
} from "metabase/browse/models";
import type { State } from "metabase/redux/store";
import { getSetting, useUserSetting } from "metabase/settings";

import { CuratedToggle } from "./CuratedFilter/CuratedToggle";

const USER_SETTING_KEY = "browse-filter-only-verified-models";

export function getDefaultModelFilters(state: State): ModelFilterSettings {
  return {
    curated: getSetting(state, USER_SETTING_KEY) ?? false,
  };
}

/**
 * This was originally designed to support multiple filters but it currently
 * just supports one.
 *
 * The Browse metrics page has a similar component
 */
export const ModelFilterControls = ({
  modelFilters,
  setModelFilters,
}: ModelFilterControlsProps) => {
  const [_userSetting, setUserSetting] = useUserSetting(USER_SETTING_KEY);

  const handleCuratedFilterChange = useCallback(
    function (curated: boolean) {
      setModelFilters({ ...modelFilters, curated });
      setUserSetting(curated);
    },
    [modelFilters, setModelFilters, setUserSetting],
  );

  const { curated } = modelFilters;
  return (
    <CuratedToggle
      curated={curated}
      handleCuratedFilterChange={handleCuratedFilterChange}
      labelWhenOn={t`Show uncurated models, too`}
      labelWhenOff={t`Only show curated models`}
    />
  );
};
