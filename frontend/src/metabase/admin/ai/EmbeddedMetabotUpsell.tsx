import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellCard } from "metabase/common/components/upsells/UpsellCard";
import { useDocsUrl } from "metabase/common/hooks";
import { Text } from "metabase/ui";

export function EmbeddedMetabotUpsell() {
  const campaign = "embedded-metabot";
  const location = "metabot-settings";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
  });
  const { url: docsUrl } = useDocsUrl("embedding/ai-chat", {
    latest: true,
    utm: { utm_campaign: campaign, utm_content: location },
  });

  return (
    <UpsellCard
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={t`Embed AI chat in your product`}
      buttonText={t`Upgrade to Metabase Pro`}
      fullWidth
      maxWidth="initial"
    >
      <Text lh="lg">
        {t`With Modular Embedding, you can put an AI chat component in your app to make it easier for your customers to get answers from data.`}{" "}
        <ExternalLink href={docsUrl}>{t`Learn more`}</ExternalLink>
      </Text>
    </UpsellCard>
  );
}
