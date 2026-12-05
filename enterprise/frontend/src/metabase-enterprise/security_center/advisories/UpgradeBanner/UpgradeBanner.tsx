import { c, t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useSelector } from "metabase/redux";
import { getShowMetabaseLinks } from "metabase/selectors/whitelabel";
import { Anchor } from "metabase/ui";

import { WarningBanner } from "../WarningBanner/WarningBanner";
import S from "../WarningBanner/WarningBanner.module.css";

const UPGRADE_DOCS_URL =
  "https://www.metabase.com/docs/latest/installation-and-operation/upgrading-metabase";

interface UpgradeBannerProps {
  targetVersion: string | null;
}

export function UpgradeBanner({ targetVersion }: UpgradeBannerProps) {
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);

  if (!targetVersion) {
    return null;
  }

  const message = c("{0} is a version number like v0.59.4")
    .t`A security update is available. Update to ${targetVersion} or later to resolve known issues.`;

  return (
    <WarningBanner
      message={message}
      data-testid="upgrade-banner"
      rightContent={
        showMetabaseLinks && (
          <Anchor
            component={ExternalLink}
            href={UPGRADE_DOCS_URL}
            className={S.link}
            fw="bold"
            size="md"
          >
            {t`View upgrade instructions`}
          </Anchor>
        )
      }
    />
  );
}
