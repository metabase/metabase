import { t } from "ttag";

import { UpsellPill } from "metabase/common/components/upsells/components";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

export const UpsellSemanticSearchPill = ({
  location,
}: {
  location: string;
}) => {
  const { url, onClick } = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
    campaign: "semantic-search",
    location,
    feature: "semantic_search",
  });
  return (
    <UpsellPill
      campaign="semantic-search"
      url={url}
      onClick={onClick}
      location={location}
    >
      {t`Get this with Pro. Try for free.`}
    </UpsellPill>
  );
};
