import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellPill } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";
import { useSetting } from "metabase/settings";

export const UpsellEmailWhitelabelPill = ({
  location,
}: {
  location: string;
}) => {
  const isHosted = useSetting("is-hosted?");
  const hasCloudSMTPFeature = useHasTokenFeature("cloud_custom_smtp");
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign: "smtp-whitelabeling",
    location,
    feature: "cloud_custom_smtp",
  });

  if (!isHosted || hasCloudSMTPFeature) {
    return null;
  }

  return (
    <UpsellPill
      campaign="smtp-whitelabeling"
      upsellAction={upsellAction}
      location={location}
    >
      {t`Whitelabel email notifications`}
    </UpsellPill>
  );
};
