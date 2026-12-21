import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellCard } from "metabase/common/components/upsells/UpsellCard";
import { UTM_LOCATION } from "metabase/embedding/embedding-iframe-sdk-setup/analytics";
import { useSdkIframeEmbedSetupContext } from "metabase/embedding/embedding-iframe-sdk-setup/context";

type Props = {
  campaign: string;
};

export const EmbeddingUpsell = ({ campaign }: Props) => {
  const { isSimpleEmbedFeatureAvailable } = useSdkIframeEmbedSetupContext();
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location: UTM_LOCATION,
  });

  if (isSimpleEmbedFeatureAvailable) {
    return null;
  }

  return (
    <UpsellCard
      upsellAction={upsellAction}
      campaign={campaign}
      location={UTM_LOCATION}
      title={t`Get more powerful embedding`}
      /* eslint-disable-next-line metabase/no-literal-metabase-strings -- Button text */
      buttonText={t`Upgrade to Metabase Pro`}
      fullWidth
      maxWidth="initial"
    >
      {t`Upgrade to get access to embeds with single sign-on, drill through, advanced theming, the modular embedding SDK, and more.`}
    </UpsellCard>
  );
};
