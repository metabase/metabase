import { t } from "ttag";

import { useUserSetting } from "metabase/settings";

import { CuratedToggle } from "../../components/CuratedToggle";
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

  const handleCuratedFilterChange = (curated: boolean) => {
    setModelFilters({ ...modelFilters, curated });
    setUserSetting(curated);
  };

  return (
    <CuratedToggle
      labelWhenOn={t`Show all models`}
      labelWhenOff={t`Only show verified or curated models`}
      curated={modelFilters.curated}
      onChange={handleCuratedFilterChange}
    />
  );
};
