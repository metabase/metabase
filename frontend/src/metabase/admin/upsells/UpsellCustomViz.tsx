import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellBanner } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";

export const UpsellCustomViz = ({ location }: { location: string }) => {
  const hasCustomViz = useHasTokenFeature("custom-viz");
  const campaign = "custom-viz";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
    feature: "custom-viz",
  });

  if (hasCustomViz) {
    return null;
  }

  return (
    <UpsellBanner
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      title={t`Build your own visualizations`}
      buttonText={t`Try for free`}
    >
      {t`Create custom chart types tailored to your data using the Custom visualizations SDK.`}
    </UpsellBanner>
  );
};
