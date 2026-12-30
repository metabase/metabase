import { t } from "ttag";

import { UpsellBanner } from "metabase/common/components/upsells/components";
import { useStoreUrl } from "metabase/common/hooks";
import { withUtmParams } from "metabase/selectors/settings";
import { useSetting } from "metabase/settings";
import { Text } from "metabase/ui";

type LOCATION = "embedding-page" | "settings-general";

export function UpsellDevInstances({ location }: { location: LOCATION }) {
  const isDevMode = useSetting("development-mode?");
  const campaign = "dev_instances";
  const url = useStoreUrl(
    "account/new-dev-instance",
    withUtmParams({ campaign, location }),
  );

  if (isDevMode) {
    return null;
  }

  return (
    <UpsellBanner
      title={t`Get a development instance`}
      campaign={campaign}
      buttonText={t`Set up`}
      upsellAction={{ kind: "externalLink", url }}
      location={location}
      dismissible
    >
      <Text c="text-secondary" lh="md">
        {t`Test out code in staging in a separate Metabase instance before deploying to production.`}
      </Text>
    </UpsellBanner>
  );
}
