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

export const getDataAppGuideTitle = () => t`How to build a data app`;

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
        {t`A data app is a custom app, with its own pages and layout, that your AI coding agent builds on your Metabase data.`}
      </Paragraph>
      <Paragraph>
        {t`Your agent builds the app on your computer and pushes it to a Git repository. Then Metabase pulls the app from that repository.`}
      </Paragraph>

      <Heading>{t`Set up your tools`}</Heading>

      <Subheading>{t`1. Install the Metabase CLI and log in:`}</Subheading>
      <Snippet
        code={`${INSTALL_CLI_COMMAND}\nmb auth login --url ${siteUrl}`}
      />

      <Subheading>
        {t`2. Add the skill to your agent. For example, for Claude Code:`}
      </Subheading>
      <Snippet code={ADD_SKILL_COMMAND} />

      <Subheading>{t`3. Publish the tables that your app needs.`}</Subheading>
      <Paragraph>
        {t`An app can read only the tables and metrics that you publish to your semantic layer. Your agent can publish what it needs.`}
      </Paragraph>

      <Subheading>{t`4. Connect a Git repository.`}</Subheading>
      <Paragraph>
        {jt`In ${(
          <Link
            key="remote-sync"
            className={CS.link}
            to={REMOTE_SYNC_SETTINGS_URL}
          >
            {t`Remote sync`}
          </Link>
        )}, connect a repository. Then clone the repository locally:`}
      </Paragraph>
      <Snippet code={CLONE_COMMANDS} />

      <Heading>{t`Build the app`}</Heading>

      <Subheading>{t`5. Prompt your agent.`}</Subheading>
      <Paragraph>
        {t`Start your agent in your local clone, and describe the app you want:`}
      </Paragraph>
      <Snippet
        code={t`Create a Metabase data app that shows our orders by month, and a table of the latest orders.`}
      />
      <Paragraph>
        {t`The agent builds the app and opens a local preview in your browser. Ask for changes until the app looks right.`}
      </Paragraph>

      <Subheading>{t`6. Ship the app.`}</Subheading>
      <Paragraph>
        {jt`Tell your agent "Ship the app to my Metabase." The agent pushes the app to your repository, then imports it into Metabase with remote sync. The agent gives you the app's URL: ${(
          <Code key="url">{`${siteUrl}${Urls.DATA_APP_ROOT_URL}/<app-slug>`}</Code>
        )}.`}
      </Paragraph>

      <Heading>{t`Share the app`}</Heading>

      <Subheading>{t`7. Add groups.`}</Subheading>
      <Paragraph>
        {jt`At first, only admins can open the app. To share the app, go to ${(
          <Link
            key="data-apps"
            className={CS.link}
            to={Urls.dataStudioDataApps()}
          >
            {t`Data apps`}
          </Link>
        )}, click your app, and add groups on the ${(
          <strong key="permissions">{t`Permissions`}</strong>
        )} tab. If ${(
          <strong key="data-access">{t`Data access`}</strong>
        )} shows ${(
          <strong key="missing-tables">{t`Missing N tables`}</strong>
        )}, give the group access to those tables.`}
      </Paragraph>

      {showMetabaseLinks && (
        <>
          <Heading>{t`Stuck?`}</Heading>
          <Paragraph>
            {jt`See ${(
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
