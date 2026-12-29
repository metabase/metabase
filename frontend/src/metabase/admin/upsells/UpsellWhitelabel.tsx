import { t } from "ttag";

import upsellWhitelabelImage from "assets/img/upsell-whitelabel.png?url";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellBigCard } from "metabase/common/components/upsells/components";
import S from "metabase/common/components/upsells/components/Upsells.module.css";
import { useHasTokenFeature } from "metabase/common/hooks";
import { useSelector } from "metabase/redux";
import { getDocsUrl, withUtmParams } from "metabase/selectors/settings";

export const UpsellWhitelabel = ({ location }: { location: string }) => {
  const isWhitelabeled = useHasTokenFeature("whitelabel");
  const campaign = "whitelabel";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
    feature: "whitelabel",
  });
  // The product requirement is to keep the docs link's UTM params in sync with the primary CTA
  const url = useSelector((state) =>
    withUtmParams({ campaign, location })(
      state,
      getDocsUrl(state, {
        page: "configuring-metabase/appearance",
        utm: { utm_campaign: "whitelabel", utm_content: "whitelabel_upsell" },
      }),
    ),
  );

  if (isWhitelabeled) {
    return null;
  }

  return (
    <UpsellBigCard
      title={t`Make Metabase look like you`}
      campaign={campaign}
      buttonText={t`Try for free`}
      upsellAction={upsellAction}
      location={location}
      illustrationSrc={upsellWhitelabelImage}
    >
      {t`Customize your internal or customer-facing analytics with your brand name, logo, colors, font and more, and hide giveaway Metabase elements.`}
      <ExternalLink className={S.SecondaryCTALink} href={url}>
        {t`Learn more`}
      </ExternalLink>
    </UpsellBigCard>
  );
};
