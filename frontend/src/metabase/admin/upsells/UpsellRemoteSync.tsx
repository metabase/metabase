import { t } from "ttag";

import upsellRemoteSyncImage from "assets/img/upsell-remote-sync.png?url";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { UpsellBigCard } from "metabase/common/components/upsells/components";
import S from "metabase/common/components/upsells/components/Upsells.module.css";
import { UPGRADE_URL } from "metabase/common/components/upsells/constants";
import { useDocsUrl, useHasTokenFeature } from "metabase/common/hooks";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { getPlan, isProPlan, useSetting } from "metabase/settings";

export const UpsellRemoteSync = ({ source }: { source: string }) => {
  const hasRemoteSync = useHasTokenFeature("remote_sync");
  const tokenFeatures = useSetting("token-features");
  const applicationName = useSelector(getApplicationName);
  const isPro = isProPlan(getPlan(tokenFeatures));
  const campaign = "remote-sync";
  const { triggerUpsellFlow } = PLUGIN_ADMIN_SETTINGS.useUpsellFlow({
    campaign,
    location: source,
  });
  const { url: remoteSyncDocsUrl } = useDocsUrl(
    "data-modeling/semantic-layer/git-integration",
  );

  if (hasRemoteSync || isPro) {
    return null;
  }

  return (
    <UpsellBigCard
      title={t`Manage your ${applicationName} content in Git`}
      campaign={campaign}
      buttonText={t`Try for free`}
      buttonLink={UPGRADE_URL}
      source={source}
      onClick={triggerUpsellFlow}
      illustrationSrc={upsellRemoteSyncImage}
    >
      {t`Keep your most important datasets, metrics, and SQL logic under version control. Sync content to a Git repository to review changes, collaborate, and maintain a production-ready source of truth.`}
      <ExternalLink className={S.SecondaryCTALink} href={remoteSyncDocsUrl}>
        {t`Learn more`}
      </ExternalLink>
    </UpsellBigCard>
  );
};
