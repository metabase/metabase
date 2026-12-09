import { t } from "ttag";

import { useUserSetting } from "metabase/settings";

import { VerifiedToggle } from "../../components/VerifiedToggle";
import { VERIFIED_MODELS_SETTING_KEY } from "../selectors";
import type { ModelFilterSettings } from "../types";

type ModelFilterControlsProps = {
  modelFilters: ModelFilterSettings;
  setModelFilters: (settings: ModelFilterSettings) => void;
};

export const ModelFilterControls = ({
  modelFilters,
  setModelFilters,
}: ModelFilterControlsProps) => {
  const [_userSetting, setUserSetting] = useUserSetting(
    VERIFIED_MODELS_SETTING_KEY,
  );

  const handleVerifiedFilterChange = (verified: boolean) => {
    setModelFilters({ ...modelFilters, verified });
    setUserSetting(verified);
  };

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
