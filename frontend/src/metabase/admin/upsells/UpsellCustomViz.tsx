import { t } from "ttag";

import { UpsellBanner } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

export const UpsellCustomViz = ({ location }: { location: string }) => {
  const hasCustomViz = useHasTokenFeature("custom-viz");
  const campaign = "custom-viz";
  const upsellAction = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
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
