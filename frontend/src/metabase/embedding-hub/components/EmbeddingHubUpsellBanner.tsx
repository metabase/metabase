import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellBanner } from "metabase/common/components/upsells/components";

type Props = {
  title: string;
  campaign: string;
  location: string;
};

export function EmbeddingHubUpsellBanner({ title, campaign, location }: Props) {
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
  });

  return (
    <UpsellBanner
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={title}
      buttonText={t`Try Metabase Pro`}
      large
    />
  );
}
