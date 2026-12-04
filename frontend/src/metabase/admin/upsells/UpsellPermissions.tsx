import { t } from "ttag";

import { UpsellBanner } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

export const UpsellPermissions = ({ location }: { location: string }) => {
  const campaign = "advanced-permissions";
  const upsellAction = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
    campaign,
    location,
    feature: "advanced_permissions",
  });

  const hasAdvancedPermissions = useHasTokenFeature("advanced_permissions");

  if (hasAdvancedPermissions) {
    return null;
  }

  return (
    <UpsellBanner
      upsellAction={upsellAction}
      campaign={campaign}
      location={location}
      buttonText={t`Try for free`}
      title={t`Get advanced permissions`}
    >
      {t`Granular control down to the row- and column-level security. Manage advanced permissions per user group, or even at the database level.`}
    </UpsellBanner>
  );
};
