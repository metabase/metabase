import { t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellBanner } from "metabase/common/components/upsells/components";
import { useHasTokenFeature } from "metabase/common/hooks";

export const UpsellPermissions = ({ location }: { location: string }) => {
  const campaign = "advanced-permissions";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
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
