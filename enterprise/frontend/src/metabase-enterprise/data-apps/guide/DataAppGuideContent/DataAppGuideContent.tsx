/* eslint-disable metabase/no-literal-metabase-strings -- Only admins see the guide, and they build data apps with the Metabase CLI. */
import { t } from "ttag";

import dataAppsExampleImage from "assets/img/data-apps-example.png";
import { Image, Stack } from "metabase/ui";

import { BuildSection } from "./BuildSection";
import { GuideParagraph } from "./GuideText";
import { HelpSection } from "./HelpSection";
import { SetupSection } from "./SetupSection";
import { ShareSection } from "./ShareSection";

export function DataAppGuideContent() {
  return (
    <Stack gap="md">
      <Image
        src={dataAppsExampleImage}
        alt={t`An example data app: a storefront overview with sales totals and charts`}
        w="100%"
        h="auto"
        bdrs="sm"
      />
      <GuideParagraph>
        {t`A data app is a custom app, with its own pages and layout, that your AI coding agent builds on your Metabase data.`}
      </GuideParagraph>
      <GuideParagraph>
        {t`Your agent builds the app on your computer and pushes it to a Git repository. Then Metabase pulls the app from that repository.`}
      </GuideParagraph>
      <SetupSection />
      <BuildSection />
      <ShareSection />
      <HelpSection />
    </Stack>
  );
}
