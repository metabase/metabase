import { t } from "ttag";

import { UpsellBanner } from "metabase/common/components/upsells/components";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

type Props = {
  title: string;
  campaign: string;
  location: string;
};

export function EmbeddingHubUpsellBanner({ title, campaign, location }: Props) {
  const cta = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({ campaign, location });

  return (
    <UpsellBanner
      {...cta}
      title={title}
      buttonText={t`Try Metabase Pro`}
      large
    />
  );
}
