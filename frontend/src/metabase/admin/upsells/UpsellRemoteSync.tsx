import { t } from "ttag";

import upsellRemoteSyncImage from "assets/img/upsell-remote-sync.png?url";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { UpsellBigCard } from "metabase/common/components/upsells/components";
import S from "metabase/common/components/upsells/components/Upsells.module.css";
import { useDocsUrl, useHasTokenFeature } from "metabase/common/hooks";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { getPlan, isProPlan, useSetting } from "metabase/settings";

export const UpsellRemoteSync = ({ location }: { location: string }) => {
  const hasRemoteSync = useHasTokenFeature("remote_sync");
  const tokenFeatures = useSetting("token-features");
  const applicationName = useSelector(getApplicationName);
  const isPro = isProPlan(getPlan(tokenFeatures));
  const campaign = "remote-sync";
  const upsellAction = PLUGIN_UPSELLS.useUpsellFlow({
    campaign,
    location,
    feature: "remote_sync",
  });
  const { url: remoteSyncDocsUrl } = useDocsUrl(
    "data-modeling/semantic-layer/git-integration",
    { utm: { utm_campaign: "remote_sync", utm_content: "remote_sync_upsell" } },
  );

  if (hasRemoteSync || isPro) {
    return null;
  }

  return (
    <UpsellBigCard
      title={t`Manage your ${applicationName} content in Git`}
      campaign={campaign}
      buttonText={t`Try for free`}
      upsellAction={upsellAction}
      location={location}
      illustrationSrc={upsellRemoteSyncImage}
    >
      {t`Keep your most important datasets, metrics, and SQL logic under version control. Sync content to a Git repository to review changes, collaborate, and maintain a production-ready source of truth.`}
      <ExternalLink className={S.SecondaryCTALink} href={remoteSyncDocsUrl}>
        {t`Learn more`}
      </ExternalLink>
    </UpsellBigCard>
  );
};
