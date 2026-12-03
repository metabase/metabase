import { t } from "ttag";

import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

import { UpsellCard } from "./UpsellCard";

export function UpsellMetabaseBanner() {
  const campaign = "remove-mb-branding";
  const location = "static-embed-settings-look-and-feel";
  const cta = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
    campaign,
    location,
    feature: "whitelabel",
  });
  return (
    <UpsellCard
      {...cta}
      title={t`Removing the banner`}
      buttonText={t`Upgrade plan`}
      fullWidth
    >
      {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- Upsell referencing the Metabase brand, only visible to admins */}
      {t`The “Powered by Metabase” banner appears on all guest embeds created with your current version. Upgrade to remove it (and customize a lot more)`}
    </UpsellCard>
  );
}
