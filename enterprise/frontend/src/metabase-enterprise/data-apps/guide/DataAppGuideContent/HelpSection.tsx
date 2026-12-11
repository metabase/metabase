import { jt, t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useDocsUrl } from "metabase/common/hooks";

import { GuideParagraph, GuideSection } from "./GuideText";

export function HelpSection() {
  const { url, showMetabaseLinks } = useDocsUrl("data-apps/getting-started");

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
