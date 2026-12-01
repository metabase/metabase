/* eslint-disable metabase/no-literal-metabase-strings -- The guide is for admins, who build data apps with the Metabase CLI. */
import type { ReactNode } from "react";
import { jt, t } from "ttag";

import dataAppsExampleImage from "assets/img/data-apps-example.png";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { useDocsUrl } from "metabase/common/hooks";
import CS from "metabase/css/core/index.css";
import { Code, Image, Text, Title } from "metabase/ui";
import * as Urls from "metabase/urls";

import { Snippet } from "./Snippet";

const REMOTE_SYNC_SETTINGS_URL = "/admin/settings/remote-sync";
const INSTALL_CLI_COMMAND = "npm install -g @metabase/cli";
const ADD_SKILL_COMMAND =
  "npx skills add metabase/agent-skills --skill metabase-cli -a claude-code";
const CLONE_COMMANDS =
  "git clone https://github.com/your-org/your-repo\ncd your-repo";

export const getDataAppGuideTitle = () => t`How to make a data app`;

const Heading = ({ children }: { children: ReactNode }) => (
  <Title order={2} fz="xl" mt="lg">
    {children}
  </Title>
);

const Subheading = ({ children }: { children: ReactNode }) => (
  <Title order={3} fz="md" mt="sm">
    {children}
  </Title>
);

const Paragraph = ({ children }: { children: ReactNode }) => (
  <Text c="text-primary" lh="1.5rem">
    {children}
  </Text>
);

/**
 * The steps to a first data app, under the guide's title. Meant to sit in a `Stack` with `gap="md"`.
 */
export function DataAppGuideContent() {
  // The address the admin is using right now, which is the one the CLI has to reach.
  const siteUrl = window.location.origin;
  const { url: gettingStartedUrl, showMetabaseLinks } = useDocsUrl(
    "data-apps/getting-started",
  );

  return (
    <>
      <Image
        src={dataAppsExampleImage}
        alt={t`An example data app: a sales overview of a storefront`}
        w="100%"
        h="auto"
        bdrs="sm"
      />
      <Paragraph>
        {t`Data apps are highly customizable interactive dashboards that your AI coding agent builds using your data in Metabase. Here's how to make one.`}
      </Paragraph>

      <Heading>{t`Set up your tools`}</Heading>

      <Subheading>{t`1. Install the Metabase CLI and log in`}</Subheading>
      <Snippet
        code={`${INSTALL_CLI_COMMAND}\nmb auth login --url ${siteUrl}`}
      />

      <Subheading>{t`2. Add the skill to your agent`}</Subheading>
      <Snippet code={ADD_SKILL_COMMAND} />

      <Subheading>{t`3. Publish the tables your app needs`}</Subheading>
      <Paragraph>
        {jt`An app can only read the tables and metrics in your ${(
          <Link
            key="semantic-layer"
            className={CS.link}
            to={Urls.dataStudioLibrary()}
          >
            {t`semantic layer`}
          </Link>
        )}.`}
      </Paragraph>

      <Subheading>{t`4. Connect a Git repository`}</Subheading>
      <Paragraph>
        {jt`Metabase gets your app from a repository. Connect one in ${(
          <Link
            key="remote-sync"
            className={CS.link}
            to={REMOTE_SYNC_SETTINGS_URL}
          >
            {t`Remote sync settings`}
          </Link>
        )}, then clone it:`}
      </Paragraph>
      <Snippet code={CLONE_COMMANDS} />

      <Heading>{t`Build the app`}</Heading>

      <Subheading>{t`5. Ask your agent`}</Subheading>
      <Paragraph>
        {t`Start your agent in the clone, and describe the app:`}
      </Paragraph>
      <Snippet
        code={t`Create a Metabase data app that shows our orders by month, and a table of the latest orders.`}
      />
      <Paragraph>
        {t`The agent starts a preview on your computer. Ask for changes until the app looks right.`}
      </Paragraph>

      <Subheading>{t`6. Ship it`}</Subheading>
      <Snippet code={t`Ship the app to my Metabase.`} />
      <Paragraph>
        {jt`Then open the app at ${(
          <Code key="url">{`${siteUrl}${Urls.DATA_APP_ROOT_URL}/<slug>`}</Code>
        )}.`}
      </Paragraph>

      <Heading>{t`Share the app`}</Heading>

      <Subheading>{t`7. Add groups`}</Subheading>
      <Paragraph>
        {jt`Only admins can open the app until you add groups on its ${(
          <strong key="permissions">{t`Permissions`}</strong>
        )} tab in ${(
          <Link
            key="data-apps"
            className={CS.link}
            to={Urls.dataStudioDataApps()}
          >
            {t`Data apps`}
          </Link>
        )}.`}
      </Paragraph>

      {showMetabaseLinks && (
        <>
          <Heading>{t`Stuck?`}</Heading>
          <Paragraph>
            {jt`Take a look at ${(
              <ExternalLink key="docs" href={gettingStartedUrl}>
                {t`Getting started with data apps`}
              </ExternalLink>
            )}.`}
          </Paragraph>
        </>
      )}
    </>
  );
}
