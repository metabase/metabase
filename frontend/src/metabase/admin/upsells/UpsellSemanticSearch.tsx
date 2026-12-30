import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellPill } from "metabase/common/components/upsells/components";

export const UpsellSemanticSearchPill = ({
  location,
}: {
  location: string;
}) => {
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign: "semantic-search",
    location,
    feature: "semantic_search",
  });
  return (
    <UpsellPill
      campaign="semantic-search"
      upsellAction={upsellAction}
      location={location}
    >
      {t`Get this with Pro. Try for free.`}
    </UpsellPill>
  );
};
