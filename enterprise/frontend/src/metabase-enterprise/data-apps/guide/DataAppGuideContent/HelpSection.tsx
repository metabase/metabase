import { jt, t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useDocsUrl } from "metabase/common/hooks";

import { GuideParagraph, GuideSection } from "./GuideText";

export function HelpSection() {
  const { url, showMetabaseLinks } = useDocsUrl("data-apps/getting-started", {
    utm: { utm_campaign: "data_apps", utm_content: "data_app_guide-help" },
  });

  if (!showMetabaseLinks) {
    return null;
  }

  return (
    <GuideSection title={t`Stuck?`}>
      <GuideParagraph>
        {jt`See ${(
          <ExternalLink key="docs" href={url}>
            {t`Getting started with data apps`}
          </ExternalLink>
        )}.`}
      </GuideParagraph>
    </GuideSection>
  );
}
