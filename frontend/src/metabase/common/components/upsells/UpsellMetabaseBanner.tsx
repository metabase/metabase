import { t } from "ttag";

import { UpsellCard } from "./UpsellCard";
import { PLUGIN_UPSELLS } from "./plugins";

export function UpsellMetabaseBanner() {
  const campaign = "remove-mb-branding";
  const location = "static-embed-settings-look-and-feel";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
    feature: "whitelabel",
  });
  return (
    <UpsellCard
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={t`Removing the banner`}
      buttonText={t`Upgrade plan`}
      fullWidth
    >
      {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- Upsell referencing the Metabase brand, only visible to admins */}
      {t`The “Powered by Metabase” banner appears on all guest embeds created with your current version. Upgrade to remove it (and customize a lot more)`}
    </UpsellCard>
  );
}
