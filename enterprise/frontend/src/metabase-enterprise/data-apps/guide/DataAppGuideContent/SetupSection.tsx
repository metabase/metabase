/* eslint-disable metabase/no-literal-metabase-strings -- Only admins see the guide, and they build data apps with the Metabase CLI. */
import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import * as Urls from "metabase/urls";

import { Snippet } from "../Snippet";

import { GuideParagraph, GuideSection, GuideStep } from "./GuideText";
import { useInstanceUrl } from "./use-instance-url";

const INSTALL_CLI_COMMAND = "npm install -g @metabase/cli";
const ADD_SKILL_COMMAND =
  "npx skills add metabase/agent-skills --skill metabase-cli -a claude-code";
const CLONE_COMMANDS =
  "git clone https://github.com/your-org/your-repo\ncd your-repo";
const REMOTE_SYNC_SETTINGS_URL = "/admin/settings/remote-sync";

export function SetupSection() {
  const instanceUrl = useInstanceUrl();

  return (
    <GuideSection title={t`Set up your tools`}>
      <GuideStep step={1} title={t`Install the Metabase CLI and log in`}>
        <Snippet
          code={`${INSTALL_CLI_COMMAND}\nmb auth login --url ${instanceUrl}`}
        />
      </GuideStep>

      <GuideStep step={2} title={t`Add the skill to your agent`}>
        <GuideParagraph>{t`For example, for Claude Code:`}</GuideParagraph>
        <Snippet code={ADD_SKILL_COMMAND} />
      </GuideStep>

      <GuideStep step={3} title={t`Publish the tables that your app needs`}>
        <GuideParagraph>
          {jt`An app can read only the tables and metrics that you publish to your ${(
            <Link
              key="semantic-layer"
              className={CS.link}
              to={Urls.dataStudioLibrary()}
            >
              {t`semantic layer`}
            </Link>
          )}. Your agent can publish what it needs.`}
        </GuideParagraph>
      </GuideStep>

      <GuideStep step={4} title={t`Connect a Git repository`}>
        <GuideParagraph>
          {jt`In ${(
            <Link
              key="remote-sync"
              className={CS.link}
              to={REMOTE_SYNC_SETTINGS_URL}
            >
              {t`Remote sync`}
            </Link>
          )}, connect a repository. Then clone the repository locally:`}
        </GuideParagraph>
        <Snippet code={CLONE_COMMANDS} />
      </GuideStep>
    </GuideSection>
  );
}
