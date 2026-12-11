import { useCallback } from "react";
import { t } from "ttag";

import { VERIFIED_MODELS_SETTING_KEY } from "metabase/browse/models";
import type { ModelFilterControlsProps } from "metabase/plugins";
import { useUserSetting } from "metabase/settings";

import { VerifiedToggle } from "./VerifiedToggle";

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
  const [_userSetting, setUserSetting] = useUserSetting(
    VERIFIED_MODELS_SETTING_KEY,
  );

  const handleVerifiedFilterChange = useCallback(
    function (verified: boolean) {
      setModelFilters({ ...modelFilters, verified });
      setUserSetting(verified);
    },
    [modelFilters, setModelFilters, setUserSetting],
  );

  const { verified } = modelFilters;
  return (
    <VerifiedToggle
      verified={verified}
      handleVerifiedFilterChange={handleVerifiedFilterChange}
      labelWhenOn={t`Show unverified models, too`}
      labelWhenOff={t`Only show verified models`}
    />
  );
};
