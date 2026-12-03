import { t } from "ttag";

import { UpsellPill } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";
import { useSetting } from "metabase/settings";

export const UpsellEmailWhitelabelPill = ({
  location,
}: {
  location: string;
}) => {
  const isHosted = useSetting("is-hosted?");
  const hasCloudSMTPFeature = useHasTokenFeature("cloud_custom_smtp");
  const { url, onClick } = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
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
      url={url}
      onClick={onClick}
      location={location}
    >
      {t`Whitelabel email notifications`}
    </UpsellPill>
  );
};
