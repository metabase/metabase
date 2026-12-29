import { jt, t } from "ttag";

import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellCard } from "metabase/common/components/upsells/UpsellCard";
import { useHasTokenFeature } from "metabase/common/hooks/use-has-token-feature";
import { Box } from "metabase/ui";

export const UpsellCacheConfig = ({ location }: { location: string }) => {
  const campaign = "cache-granular-controls";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
    feature: "cache_granular_controls",
  });
  const hasCache = useHasTokenFeature("cache_granular_controls");

  if (hasCache) {
    return null;
  }

  return (
    <Box>
      <UpsellCard
        upsellAction={upsellAction}
        campaign={campaign}
        location={location}
        title={t`Control your caching`}
        buttonText={t`Try Metabase Pro`}
      >
        {jt`Get granular caching controls for each database, dashboard, and query with ${(
          <strong key="label">{t`Metabase Pro.`}</strong>
        )}`}
      </UpsellCard>
    </Box>
  );
};
