import { c, t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Anchor } from "metabase/ui";

import { useSecurityCenterDocsUrl } from "../../hooks/use-security-center-docs-url";
import { WarningBanner } from "../WarningBanner/WarningBanner";
import S from "../WarningBanner/WarningBanner.module.css";

interface UpgradeBannerProps {
  targetVersion: string | null;
}

export function UpgradeBanner({ targetVersion }: UpgradeBannerProps) {
  const { url: upgradeDocsUrl, showMetabaseLinks } = useSecurityCenterDocsUrl(
    "installation-and-operation/upgrading-metabase",
    {
      latest: true,
      utm: { utm_campaign: "security_center", utm_content: "upgrade_banner" },
    },
  );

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
            href={upgradeDocsUrl}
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
