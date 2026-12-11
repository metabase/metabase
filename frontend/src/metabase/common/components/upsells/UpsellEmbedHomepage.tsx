import { t } from "ttag";

import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";
import { Text } from "metabase/ui";

import { UpsellCard } from "./UpsellCard";

const campaign = "advanced-embeds";

export const UpsellEmbedHomepage = ({ location }: { location: string }) => {
  const upsellAction = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
    campaign,
    location,
  });
  return (
    <UpsellCard
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={t`More advanced embeds`}
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- Upsell for Metabase Pro, only visible to admins
      buttonText={t`Try Metabase Pro`}
      style={{
        minWidth: "13.5rem",
        backgroundColor: "transparent",
      }}
    >
      <Text size="sm" lh="md" ta="center">
        {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- Upsell for Metabase Pro, only visible to admins */}
        {t`Give your customers the full power of Metabase in your own app, with SSO, advanced permissions, customization, and more.`}
      </Text>
    </UpsellCard>
  );
};
