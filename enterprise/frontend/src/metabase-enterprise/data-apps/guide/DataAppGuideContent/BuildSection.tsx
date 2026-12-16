import { jt, t } from "ttag";

import { Code } from "metabase/ui";
import * as Urls from "metabase/urls";

import { Snippet } from "../Snippet";

import { GuideParagraph, GuideSection, GuideStep } from "./GuideText";
import { useInstanceUrl } from "./use-instance-url";

export function BuildSection() {
  const instanceUrl = useInstanceUrl();
  const appUrl = `${instanceUrl}${Urls.DATA_APP_ROOT_URL}/<app-slug>`;

  return (
    <GuideSection title={t`Build the app`}>
      <GuideStep step={5} title={t`Prompt your agent.`}>
        <GuideParagraph>
          {t`Start your agent in your local clone, and describe the app you want:`}
        </GuideParagraph>
        <Snippet
          // eslint-disable-next-line metabase/no-literal-metabase-strings -- Only admins see the guide.
          code={t`Create a Metabase data app that shows our orders by month, and a table of the latest orders.`}
        />
        <GuideParagraph>
          {t`The agent builds the app and opens a local preview in your browser. Ask for changes until the app looks right.`}
        </GuideParagraph>
      </GuideStep>

      <GuideStep step={6} title={t`Ship the app.`}>
        <GuideParagraph>
          {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- Only admins see the guide. */}
          {jt`Tell your agent "Ship the app to my Metabase." The agent pushes the app to your repository, then imports it into Metabase with Git integration. The agent gives you the app's URL: ${(
            <Code key="url">{appUrl}</Code>
          )}.`}
        </GuideParagraph>
      </GuideStep>
    </GuideSection>
  );
}
