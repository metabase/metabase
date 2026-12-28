import { t } from "ttag";

import { useUrlState } from "metabase/common/hooks/use-url-state";
import { useSelector } from "metabase/redux";
import { useLocation, useNavigate } from "metabase/router";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Tabs } from "metabase/ui";
import { useAdminSettingWithBlurInput } from "metabase-enterprise/ai-controls/hooks";
import {
  PATHS,
  adminAiPath,
  tenantPromptPath,
} from "metabase-enterprise/ai-controls/paths";

import S from "./MetabotSystemPromptsPage.module.css";
import { PromptEditor } from "./PromptEditor";
import { TenantPromptsTab } from "./TenantPromptsTab";
import type { TenantPromptColumn } from "./types";
import { urlStateConfig } from "./url-state";
import { useHasTenantPrompts } from "./useHasTenantPrompts";

type SystemPromptSettingKey =
  | "metabot-chat-system-prompt"
  | "metabot-nlq-system-prompt"
  | "metabot-sql-system-prompt";

type SystemPromptPageProps = {
  title: string;
  description: string;
  settingKey: SystemPromptSettingKey;
  tenantColumn: TenantPromptColumn;
  path: string;
};

function SystemPromptPage(props: SystemPromptPageProps) {
  const { title, description, settingKey } = props;
  const hasTenantPrompts = useHasTenantPrompts();

  if (hasTenantPrompts) {
    return <SystemPromptTabs {...props} />;
  }
  return (
    <SettingsPageWrapper
      title={title}
      description={description}
      className={S.wrapper}
    >
      <AllUsersPrompt label={title} settingKey={settingKey} />
    </SettingsPageWrapper>
  );
}

function SystemPromptTabs({
  title,
  description,
  settingKey,
  tenantColumn,
  path,
}: SystemPromptPageProps) {
  const navigate = useNavigate();
  const [{ tab, query, page }, { patchUrlState, searchString }] = useUrlState(
    useLocation(),
    urlStateConfig,
  );

  return (
    <SettingsPageWrapper
      title={title}
      description={description}
      className={tab === "all-users" ? S.wrapper : undefined}
    >
      <Tabs
        className={S.tabs}
        value={tab}
        onChange={(value) =>
          value && patchUrlState({ tab: value }, { immediate: true })
        }
      >
        <Tabs.List mb="lg">
          <Tabs.Tab value="all-users">{t`All users`}</Tabs.Tab>
          <Tabs.Tab value="specific-tenants">{t`Specific tenants`}</Tabs.Tab>
        </Tabs.List>

        {/* Kept mounted, because a new mount before a save has returned would load the old text. */}
        <Tabs.Panel value="all-users" className={S.allUsersPanel} keepMounted>
          <AllUsersPrompt label={title} settingKey={settingKey} />
        </Tabs.Panel>

        <Tabs.Panel value="specific-tenants">
          <TenantPromptsTab
            column={tenantColumn}
            searchText={query}
            onSearchTextChange={(value) =>
              patchUrlState({ query: value, page: 0 })
            }
            page={page}
            onPageChange={(value) =>
              patchUrlState({ page: value }, { immediate: true })
            }
            onRowClick={(tenant) =>
              navigate({
                pathname: tenantPromptPath(path, tenant.id),
                search: searchString,
              })
            }
          />
        </Tabs.Panel>
      </Tabs>
    </SettingsPageWrapper>
  );
}

type AllUsersPromptProps = {
  label: string;
  settingKey: SystemPromptSettingKey;
};

function AllUsersPrompt({ label, settingKey }: AllUsersPromptProps) {
  const { handleInputChange, handleBlur, inputValue } =
    useAdminSettingWithBlurInput(settingKey);

  return (
    <PromptEditor
      label={label}
      value={inputValue || ""}
      onChange={handleInputChange}
      onBlur={handleBlur}
    />
  );
}

export function MetabotChatPromptPage() {
  const applicationName = useSelector(getApplicationName);

  return (
    <SystemPromptPage
      title={t`AI chat prompt instructions`}
      description={t`Add instructions here for the sidebar AI chat experience in ${applicationName} and for Metabot in Slack. You might want to give instructions about tone, types of entities to prefer, and things like that.`}
      settingKey="metabot-chat-system-prompt"
      tenantColumn="chat_system_prompt"
      path={adminAiPath(PATHS.chatPrompt)}
    />
  );
}

export function NaturalLanguagePromptPage() {
  const applicationName = useSelector(getApplicationName);

  return (
    <SystemPromptPage
      title={t`Natural language query prompt instructions`}
      description={t`Add instructions for the "AI exploration" or natural language query experience in ${applicationName}. You could suggest tables to prefer in answers, specific chart types to default to, and more.`}
      settingKey="metabot-nlq-system-prompt"
      tenantColumn="nlq_system_prompt"
      path={adminAiPath(PATHS.naturalLanguagePrompt)}
    />
  );
}

export function SqlGenerationPromptPage() {
  return (
    <SystemPromptPage
      title={t`SQL generation prompt instructions`}
      description={t`If you have preferences about joins, uppercase vs. lowercase, how many spaces to use for indentation, or anything else SQL-related, this is the place to put it.`}
      settingKey="metabot-sql-system-prompt"
      tenantColumn="sql_system_prompt"
      path={adminAiPath(PATHS.sqlGenerationPrompt)}
    />
  );
}
